package world.willfrog.datafrog.server.objectdata.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.datafrog.server.objectdata.domain.AssertionSpec;
import world.willfrog.datafrog.server.objectdata.domain.AssertionStatus;
import world.willfrog.datafrog.server.objectdata.domain.CatalogAction;
import world.willfrog.datafrog.server.objectdata.domain.DataObject;
import world.willfrog.datafrog.server.objectdata.domain.SemanticRef;
import world.willfrog.datafrog.server.objectdata.repo.BackfillDayMapper;
import world.willfrog.datafrog.server.objectdata.repo.CatalogRecordMapper;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectMapper;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectRow;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectVersionMapper;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectVersionRow;
import world.willfrog.datafrog.server.maintenance.SemanticIndexFailureCounter;
import world.willfrog.datafrog.server.semanticindex.SemanticIndexService;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 数据对象登记门面。
 *
 * 写入次序（登记/升版/追加）：挂靠校验→约定校验→CSV 写成同卷暂存（不以 `.parquet` 结尾）
 * →对象行 FOR UPDATE 短事务内按 part_count+1 原子改名并推进水位。改名后若后续步骤失败，
 * 仍持行锁删除刚提交的 part 或版本目录再抛出，库行随事务回滚；事务外只删除仍未改名的暂存。
 * 暂存先行写出，读方只认 `part-NNNNNN.parquet`；序号在锁内分配。
 *
 * 台账 actor：本模块是 Dubbo 内部入口，身份与鉴权归对外接口层。
 * 当前以 owner 字段（登记）或 system（追加/升版/删除）记台账，登录接入后替换为真实调用方。
 */
@Service
public class DataObjectRegistryService {

 /** 登记命令（rpc 层从 proto 请求装配）。 */
    public record RegisterCommand(
            String name,
            String description,
            String sourceType,
            String owner,
            String visibility,
            List<SemanticRef> semanticRefs,
            String coverageScope,
            String frequency,
            String genMethod,
            String genTask,
            List<String> inputs,
            List<String> primaryKey,
            String adjustment,
            String ccy,
            String exportFormat,
            String compression,
            String coverageStart,
            String coverageEnd,
            byte[] csvContent,
            List<AssertionSpec> assertions,
 // 保留策略两键：null = 未设置；启用前 register 上方直接拒绝非空值。
            Integer retentionDays,
            Integer versionKeepLast) {
    }

 /** 登记卡视图：对象行 + ACTIVE 版本行数据覆盖四项的读取时投影 + 断言汇总现算。 */
    public record CardView(DataObject object, long rowCount, String coverageStart, String coverageEnd,
                           String contentChecksum, AssertionStatus assertionStatus) {
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Logger log = LoggerFactory.getLogger(DataObjectRegistryService.class);

 /** ReadObjectData 单页字节上限（1MB：请求超出取上限值）。 */
    static final int MAX_READ_PAGE_BYTES = 1024 * 1024;

    private static final Pattern PART_FILE = Pattern.compile("^part-(\\d{6})\\.parquet$");

 /** depends_on 递归深度上限（深度到 10 仍需递归时只判那一条不通过）。 */
    private static final int MAX_DEPENDS_DEPTH = 10;

 /** 三个日期过滤条件的格式从轻校验（YYYY-MM-DD：库内 TEXT 日期同字典序即时间序，按字符串比较）。 */
    private static final Pattern FILTER_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    private final DataObjectMapper objectMapper;
    private final DataObjectVersionMapper versionMapper;
    private final CatalogRecordMapper catalogMapper;
    private final BackfillDayMapper backfillDayMapper;
    private final SemanticDefinitionService definitionService;
    private final ContentStorageService contentStore;
    private final ConventionValidator validator;
    private final SemanticIndexService semanticIndex;
    private final SemanticIndexFailureCounter indexFailureCounter;
    private final TransactionTemplate tx;

    public DataObjectRegistryService(DataObjectMapper objectMapper, DataObjectVersionMapper versionMapper,
                                     CatalogRecordMapper catalogMapper, BackfillDayMapper backfillDayMapper,
                                     SemanticDefinitionService definitionService,
                                     ContentStorageService contentStore, ConventionValidator validator,
                                     SemanticIndexService semanticIndex,
                                     SemanticIndexFailureCounter indexFailureCounter,
                                     PlatformTransactionManager transactionManager) {
        this.objectMapper = objectMapper;
        this.versionMapper = versionMapper;
        this.catalogMapper = catalogMapper;
        this.backfillDayMapper = backfillDayMapper;
        this.definitionService = definitionService;
        this.contentStore = contentStore;
        this.validator = validator;
        this.semanticIndex = semanticIndex;
        this.indexFailureCounter = indexFailureCounter;
        this.tx = new TransactionTemplate(transactionManager);
    }

    public CardView register(RegisterCommand cmd) {
 // 非正整数的非空值拒绝。保留策略未启用时，带任何非空值也拒绝。空值照收。
        if (cmd.retentionDays() != null && cmd.retentionDays() <= 0) {
            throw new ObjectStoreExceptions.RetentionPolicyInvalidException(
                    "retention_days 须为正整数，收到: " + cmd.retentionDays());
        }
        if (cmd.versionKeepLast() != null && cmd.versionKeepLast() <= 0) {
            throw new ObjectStoreExceptions.RetentionPolicyInvalidException(
                    "version_keep_last 须为正整数，收到: " + cmd.versionKeepLast());
        }
        if (cmd.retentionDays() != null || cmd.versionKeepLast() != null) {
            throw new ObjectStoreExceptions.RetentionPolicyInvalidException(
                    "登记暂不接受保留策略参数 retention_days / version_keep_last");
        }
        definitionService.requireAll(cmd.semanticRefs());
        List<String> missingInputs = new ArrayList<>();
        for (String input : cmd.inputs()) {
            DataObjectRow row = objectMapper.getById(input);
            if (row == null || !"ACTIVE".equals(row.status())) {
                missingInputs.add(input);
            }
        }
        validator.validateRegistration(cmd, missingInputs);

        String id = generateId();
        String contentPath = id + "/v1";
        ContentStorageService.PendingPart pending = contentStore.writePendingPart(cmd.csvContent());
        long now = System.currentTimeMillis();
        try {
            tx.executeWithoutResult(status -> {
                objectMapper.insert(toRow(cmd, id, now));
                objectMapper.lockById(id);
                versionMapper.insert(id, 1, "", null, cmd.coverageStart(), contentPath, now);
                ContentStorageService.StoredPart committedPart = contentStore.commitPart(contentPath, pending, 1);
                try {
                    String aggregate = contentStore.contentChecksum(contentPath);
                    versionMapper.advanceWatermark(id, 1, Jsons.jsonScalar(committedPart.sha256()),
                            committedPart.rowCount(), cmd.coverageEnd(), aggregate, now);
                    catalogMapper.insert(id, CatalogAction.REGISTERED.name(), cmd.owner(),
                            "登记 v1，1 个 part，" + committedPart.rowCount() + " 行", now);
                } catch (RuntimeException e) {
                    contentStore.deleteVersionDirQuietly(contentPath);
                    throw e;
                }
            });
        } catch (RuntimeException e) {
            contentStore.deletePendingQuietly(pending);
            throw e;
        }
 // 语义索引写入点 REGISTERED：元数据事务成功后才写向量
        upsertIndexQuietly(id, cmd.name(), cmd.description(), cmd.owner(), persistVisibility(cmd));
        recomputeContinuousCompleteQuietly(id);
        return get(id);
    }

    public CardView append(String objectId, byte[] csvContent, String note) {
        requireVisible(objectId);
        DataObjectVersionRow preview = requireActiveVersion(objectId);
        contentStore.assertSameColumns(preview.contentPath(), csvContent);
        ContentStorageService.PendingPart pending = contentStore.writePendingPart(csvContent);
        String pendingMaxDate = contentStore.maxDateInFile(pending.tempFile());
        long now = System.currentTimeMillis();
        try {
            tx.executeWithoutResult(status -> {
                objectMapper.lockById(objectId);
                DataObjectVersionRow active = requireActiveVersion(objectId);
                if (active.version() != preview.version()
                        || !Objects.equals(active.contentPath(), preview.contentPath())) {
                    throw new ObjectStoreExceptions.ExpectedBaseSupersededException(
                            objectId, preview.version(), active.version());
                }
                int seq = active.partCount() + 1;
                ContentStorageService.StoredPart committedPart =
                        contentStore.commitPart(active.contentPath(), pending, seq);
                try {
                    String aggregate = contentStore.contentChecksum(active.contentPath());
                    String newCoverageEnd = maxCoverageEnd(active.coverageEnd(), pendingMaxDate);
                    int updated = versionMapper.advanceWatermark(objectId, active.version(),
                            Jsons.jsonScalar(committedPart.sha256()),
                            active.rowCount() + committedPart.rowCount(),
                            newCoverageEnd, aggregate, now);
                    if (updated != 1) {
                        throw new ObjectStoreExceptions.NoActiveVersionException(objectId);
                    }
                    catalogMapper.insert(objectId, CatalogAction.APPENDED.name(), "system",
                            "追加 " + committedPart.rowCount() + " 行"
                                    + (note == null || note.isBlank() ? "" : "：" + note), now);
                } catch (RuntimeException e) {
                    contentStore.deletePartQuietly(active.contentPath(), committedPart.fileName());
                    throw e;
                }
            });
        } catch (RuntimeException e) {
            deleteUnrecordedParts(objectId);
            contentStore.deletePendingQuietly(pending);
            throw e;
        }
 // 追加不写语义索引：APPENDED 只动数据覆盖日期不动描述，
 // 重写向量是浪费
        recomputeContinuousCompleteQuietly(objectId);
        return get(objectId);
    }

    public CardView newVersion(String objectId, String versionNote, String coverageStart, String coverageEnd,
                               byte[] csvContent) {
        if (versionNote == null || versionNote.isBlank()) {
            throw new ObjectStoreExceptions.InvalidArgumentException("升版必须给版本说明（修正或重算）");
        }
        validator.validateCoverage(coverageStart, coverageEnd);
        DataObjectRow object = requireVisible(objectId);
        ContentStorageService.PendingPart pending = contentStore.writePendingPart(csvContent);
        long now = System.currentTimeMillis();
        try {
            tx.executeWithoutResult(status -> {
                objectMapper.lockById(objectId);
                DataObjectVersionRow active = requireActiveVersion(objectId);
                DataObjectRow locked = objectMapper.getById(objectId);
                int newVersion = Math.max(locked.currentVersion(), active.version()) + 1;
                if (versionMapper.get(objectId, newVersion) != null) {
                    throw new ObjectStoreExceptions.DuplicateVersionException(objectId, newVersion);
                }
                String contentPath = objectId + "/v" + newVersion;
                versionMapper.supersede(objectId, active.version());
                versionMapper.insert(objectId, newVersion, versionNote, active.version(), coverageStart,
                        contentPath, now);
                ContentStorageService.StoredPart committedPart = contentStore.commitPart(contentPath, pending, 1);
                try {
                    String aggregate = contentStore.contentChecksum(contentPath);
                    versionMapper.advanceWatermark(objectId, newVersion, Jsons.jsonScalar(committedPart.sha256()),
                            committedPart.rowCount(), coverageEnd, aggregate, now);
                    objectMapper.updateCurrentVersion(objectId, newVersion, now);
                    catalogMapper.insert(objectId, CatalogAction.MODIFIED.name(), "system",
                            "升版 v" + active.version() + "→v" + newVersion + "：" + versionNote, now);
                } catch (RuntimeException e) {
                    contentStore.deleteVersionDirQuietly(contentPath);
                    throw e;
                }
            });
        } catch (RuntimeException e) {
            contentStore.deletePendingQuietly(pending);
            throw e;
        }
 // 语义索引写入点 MODIFIED：当前升版不改名字与描述，
 // 本次写入是同内容幂等刷新；挂在这里是为了将来出现改描述的升版路径时不用补挂点
        upsertIndexQuietly(objectId, object.name(), object.description(), object.owner(), object.visibility());
        recomputeContinuousCompleteQuietly(objectId);
        return get(objectId);
    }

 /**
 * 修改任务升版：在升版事务内读取当前有效版本，与任务落定的基准版本核对。
 * 两者不相等时抛出 ExpectedBaseSupersededException，不写新版本。
 * 并发双登记由版本行主键 (object_id, version) 的唯一约束处理：两个事务同基线同时升版时，后提交者撞唯一冲突失败。
 *
 * 对外 CreateNewVersion 入口走 {@link #newVersion}；本方法供修改任务登记段调用，在 newVersion 之上增加事务内基准核对。
 */
    public CardView newVersionFromBase(String objectId, int expectedBaseVersion, String versionNote,
                                       String coverageStart, String coverageEnd, byte[] csvContent) {
        if (versionNote == null || versionNote.isBlank()) {
            throw new ObjectStoreExceptions.InvalidArgumentException("升版必须给版本说明（修正或重算）");
        }
        validator.validateCoverage(coverageStart, coverageEnd);
        DataObjectRow object = requireVisible(objectId);
        DataObjectVersionRow preview = requireActiveVersion(objectId);
        if (preview.version() != expectedBaseVersion) {
            throw new ObjectStoreExceptions.ExpectedBaseSupersededException(
                    objectId, expectedBaseVersion, preview.version());
        }
        ContentStorageService.PendingPart pending = contentStore.writePendingPart(csvContent);
        long now = System.currentTimeMillis();
        try {
            tx.executeWithoutResult(status -> {
                objectMapper.lockById(objectId);
                DataObjectVersionRow current = requireActiveVersion(objectId);
                if (current.version() != expectedBaseVersion) {
                    throw new ObjectStoreExceptions.ExpectedBaseSupersededException(
                            objectId, expectedBaseVersion, current.version());
                }
                DataObjectRow locked = objectMapper.getById(objectId);
                int newVersionNo = Math.max(locked.currentVersion(), current.version()) + 1;
                if (versionMapper.get(objectId, newVersionNo) != null) {
                    throw new ObjectStoreExceptions.DuplicateVersionException(objectId, newVersionNo);
                }
                String contentPath = objectId + "/v" + newVersionNo;
                versionMapper.supersede(objectId, current.version());
                versionMapper.insert(objectId, newVersionNo, versionNote, current.version(), coverageStart,
                        contentPath, now);
                ContentStorageService.StoredPart committedPart = contentStore.commitPart(contentPath, pending, 1);
                try {
                    String aggregate = contentStore.contentChecksum(contentPath);
                    versionMapper.advanceWatermark(objectId, newVersionNo, Jsons.jsonScalar(committedPart.sha256()),
                            committedPart.rowCount(), coverageEnd, aggregate, now);
                    objectMapper.updateCurrentVersion(objectId, newVersionNo, now);
                    catalogMapper.insert(objectId, CatalogAction.MODIFIED.name(), "system",
                            "升版 v" + current.version() + "→v" + newVersionNo + "：" + versionNote, now);
                } catch (RuntimeException e) {
                    contentStore.deleteVersionDirQuietly(contentPath);
                    throw e;
                }
            });
        } catch (RuntimeException e) {
            contentStore.deletePendingQuietly(pending);
            throw e;
        }
 // 语义索引写入点 MODIFIED（与 newVersion 同一挂点理由）
        upsertIndexQuietly(objectId, object.name(), object.description(), object.owner(), object.visibility());
        recomputeContinuousCompleteQuietly(objectId);
        return get(objectId);
    }

    public CardView requestPublish(String objectId) {
        DataObjectRow row = requireVisible(objectId);
        if (!world.willfrog.datafrog.server.objectdata.domain.Visibility.PRIVATE.value().equals(row.visibility())) {
            throw new ObjectStoreExceptions.InvalidArgumentException(
                    "只有 private 对象可以申请公开，当前可见性: " + row.visibility());
        }
        return writeVisibility(row, world.willfrog.datafrog.server.objectdata.domain.Visibility.PENDING_PUBLIC.value());
    }

    public CardView reviewPublish(String objectId, boolean approve) {
        DataObjectRow row = requireVisible(objectId);
        if (!world.willfrog.datafrog.server.objectdata.domain.Visibility.PENDING_PUBLIC.value()
                .equals(row.visibility())) {
            throw new ObjectStoreExceptions.InvalidArgumentException(
                    "只有 pending_public 对象可以审核，当前可见性: " + row.visibility());
        }
        String next = approve
                ? world.willfrog.datafrog.server.objectdata.domain.Visibility.PUBLIC.value()
                : world.willfrog.datafrog.server.objectdata.domain.Visibility.PRIVATE.value();
        return writeVisibility(row, next);
    }

    private CardView writeVisibility(DataObjectRow row, String visibility) {
        long now = System.currentTimeMillis();
        objectMapper.updateVisibility(row.id(), visibility, now);
        upsertIndexQuietly(row.id(), row.name(), row.description(), row.owner(), visibility);
        return get(row.id());
    }

    public void delete(String objectId) {
        requireVisible(objectId);
        long now = System.currentTimeMillis();
        tx.executeWithoutResult(status -> {
            objectMapper.markDeleted(objectId, now);
            catalogMapper.insert(objectId, CatalogAction.DELETED.name(), "system", "软删（保留策略任务前不物理删）", now);
        });
        // 删除时同步摘除向量点：软删事务完成后调用 deleteByObjectId。
        // 失败只记 error 日志并计入失败计数，不推翻删除事实。
        // 向量点残留由重建入口对账清理。删除不级联派生对象引用，对象行永久保留作墓碑。
        deleteIndexQuietly(objectId);
    }

    public CardView get(String objectId) {
        DataObjectRow object = requireVisible(objectId);
        DataObjectVersionRow active = requireActiveVersion(objectId);
        return new CardView(toDomain(object), active.rowCount(), active.coverageStart(),
                active.coverageEnd(), active.contentChecksum(), assertionStatusOf(objectId));
    }

    public String activeContentPath(String objectId) {
        requireVisible(objectId);
        return requireActiveVersion(objectId).contentPath();
    }

    public record ListPage(List<CardView> cards, long total) {
    }

    public ListPage list(int limit, int offset) {
        List<CardView> cards = new ArrayList<>();
        for (DataObjectRow row : objectMapper.listActive(limit, offset)) {
            cards.add(cardOf(row, new HashMap<>()));
        }
        return new ListPage(cards, objectMapper.countActive());
    }

 /**
 * 过滤枚举（两段式）。无断言状态过滤（statusFilter=null）时走 SQL
 * LIMIT/OFFSET 直出；有断言状态过滤时 SQL 不做 OFFSET——按其余条件取候选（按 id 序），
 * 逐对象 assertionStatusOf 现算滤完，再按 page_token 偏移量切页（token 仍是过滤后流的偏移量，
 * 不编码过滤条件）。同一请求内 depends_on 链上的对象按 object_id 记忆化，避免重复求值。
 */
    public ListPage list(DataObjectMapper.ListFilters filters, AssertionStatus statusFilter, int limit, int offset) {
        validateFilterDates(filters);
        Map<String, AssertionStatus> memo = new HashMap<>();
        if (statusFilter == null) {
            List<CardView> cards = new ArrayList<>();
            for (DataObjectRow row : objectMapper.listFiltered(filters, limit, offset)) {
                cards.add(cardOf(row, memo));
            }
            return new ListPage(cards, objectMapper.countFiltered(filters));
        }
        List<CardView> matched = new ArrayList<>();
        for (DataObjectRow row : objectMapper.listFiltered(filters, null, 0)) {
            CardView card = cardOf(row, memo);
            if (card.assertionStatus() == statusFilter) {
                matched.add(card);
            }
        }
        int from = Math.min(offset, matched.size());
        int to = Math.min(from + limit, matched.size());
        return new ListPage(List.copyOf(matched.subList(from, to)), matched.size());
    }

 /** 单行组卡：数据覆盖四项投影 + 断言汇总现算（依赖链结论走同一份 memo）。 */
    private CardView cardOf(DataObjectRow row, Map<String, AssertionStatus> memo) {
        DataObjectVersionRow active = versionMapper.getActive(row.id());
        if (active == null) {
            throw new ObjectStoreExceptions.NoActiveVersionException(row.id());
        }
        return new CardView(toDomain(row), active.rowCount(), active.coverageStart(), active.coverageEnd(),
                active.contentChecksum(), statusOf(row.id(), new HashSet<>(), 0, memo, null));
    }

 /** 断言单条现算结果（spec 原样带回；actual/reason 供详单展示）。 */
    public record AssertionOutcome(AssertionSpec spec, boolean passed, String actual, String reason) {
    }

 /** 断言详单应答视图（GetAvailabilityAssertions）：逐条现算结果 + 汇总。 */
    public record AssertionsView(AssertionStatus status, List<AssertionOutcome> details) {
    }

 /** 断言汇总现算入口：卡片投影与 freshness 摘要用；逐条详单走 {@link #assertionsOf}。 */
    public AssertionStatus assertionStatusOf(String objectId) {
        return statusOf(objectId, new HashSet<>(), 0, new HashMap<>(), null);
    }

    public AssertionsView assertionsOf(String objectId) {
        requireVisible(objectId);
        requireActiveVersion(objectId);
        List<AssertionOutcome> details = new ArrayList<>();
        AssertionStatus status = statusOf(objectId, new HashSet<>(), 0, new HashMap<>(), details);
        return new AssertionsView(status, details);
    }

 /** freshness 应答视图。note 文案按三种情形统一；日期有值且无空洞时为空串。 */
    public record FreshnessView(String coverageEnd, String continuousCompleteDate, boolean hasGapAfterWatermark,
                                String note, AssertionStatus assertionStatus) {
    }

 /**
 * freshness 查询三种情形。连续完整日两列由登记、追加、升版写入；查询时若两列都空，
 * 会先调用重算写回再读。两列都空→日期空、has_gap 假、note「还没有连续完整日」；
 * 日期有值且 has_gap 假→返回日期、不附补数说明；日期有值且 has_gap 真→note 说明
 * 下一轮从连续完整日的下一个开市日起补（消费方按开市日日历自算具体日，应答不带推算出的补数日）。
 */
    public FreshnessView freshness(String objectId) {
        requireVisible(objectId);
        DataObjectVersionRow active = requireActiveVersion(objectId);
        if (active.continuousCompleteDate() == null && active.hasGapAfterWatermark() == null) {
            recomputeContinuousCompleteQuietly(objectId);
            active = requireActiveVersion(objectId);
        }
        String date = active.continuousCompleteDate();
        boolean gap = Boolean.TRUE.equals(active.hasGapAfterWatermark());
        String note;
        if (date == null || date.isBlank()) {
            gap = false;
            date = "";
            note = "还没有连续完整日";
        } else if (gap) {
            note = "连续完整日之后有空洞，下一轮从连续完整日的下一个开市日起补";
        } else {
            note = "";
        }
        return new FreshnessView(active.coverageEnd() == null ? "" : active.coverageEnd(), date, gap, note,
                assertionStatusOf(objectId));
    }

 /** ReadObjectData 单页应答视图：partIndex 为 part-%06d 的 1 起序号（按文件名升序）；nextPageToken 空串=读完。 */
    public record DataPageView(byte[] data, String nextPageToken, int partIndex, boolean partBoundaryEnd) {
    }

 /**
 * 按版本读已入库内容的一段字节（对象数据进沙箱的主通道）。只读不写：不重算数据覆盖事实、
 * 不触碰导出目录（导出仍走 ExportDataObject）。version 空/0 解析为当前 ACTIVE 版本；
 * page_size 服务端钳制（<=0 取默认、超出取上限，均 {@link #MAX_READ_PAGE_BYTES}）；
 * 游标编码 (part_index, byte_offset)；part 按文件名升序（与版本行 content_checksum 的拼接
 * 定义同序）；一页不跨 part——取 min(剩余页上限, 当前 part 剩余字节)，页尾恰在 part 末尾时
 * partBoundaryEnd=true（调用方据此把流拆回 part 文件集合）。
 */
    public DataPageView readObjectData(String objectId, int versionParam, String pageToken, int pageSize) {
        requireVisible(objectId);
        DataObjectVersionRow row = versionParam <= 0 ? requireActiveVersion(objectId)
                : requireVersion(objectId, versionParam);
        int size = pageSize <= 0 ? MAX_READ_PAGE_BYTES : Math.min(pageSize, MAX_READ_PAGE_BYTES);
        List<String> parts = contentStore.listPartFileNames(row.contentPath());
        long[] cursor = decodeReadCursor(pageToken);
        int partIndex = (int) cursor[0];
        long byteOffset = cursor[1];
 // 防御：游标落在 part 末尾或空 part 上时顺移到下一个 part（本服务签发的游标不会出现这种形态）
        while (partIndex <= parts.size()
                && contentStore.partSize(row.contentPath(), parts.get(partIndex - 1)) <= byteOffset) {
            partIndex++;
            byteOffset = 0;
        }
        if (partIndex > parts.size()) {
            return new DataPageView(new byte[0], "", 0, false);
        }
        String partFile = parts.get(partIndex - 1);
        long partSize = contentStore.partSize(row.contentPath(), partFile);
        int take = (int) Math.min((long) size, partSize - byteOffset);
        byte[] data = contentStore.readPartRange(row.contentPath(), partFile, byteOffset, take);
        boolean boundaryEnd = byteOffset + data.length >= partSize;
        String next = boundaryEnd && partIndex >= parts.size() ? ""
                : encodeReadCursor(boundaryEnd ? partIndex + 1 : partIndex,
                        boundaryEnd ? 0 : byteOffset + data.length);
        return new DataPageView(data, next, partIndex, boundaryEnd);
    }

    public record ExportView(int version, ContentStorageService.ExportResult result) {
    }

    public ExportView export(String objectId, int versionParam) {
        DataObjectRow object = requireVisible(objectId);
        DataObjectVersionRow row = versionParam <= 0
                ? requireActiveVersion(objectId)
                : requireVersion(objectId, versionParam);
        return new ExportView(row.version(), contentStore.exportCsv(objectId, row.version(), row.contentPath(),
                object.exportFormat(), object.compression()));
    }

    public List<String> listCatalogActions(String objectId, int limit) {
        List<String> actions = new ArrayList<>();
        for (var record : catalogMapper.listByObject(objectId, limit)) {
            actions.add(record.action() + " " + record.summary() + " @" + record.createdAt());
        }
        return actions;
    }

 /**
 * 语义索引写入的静默封装：元数据落库是权威事实，索引可以按台账重建，
 * 所以向量写入失败只记 error 日志留重建线索，不推翻已成功的登记或升版。
     * 失败计数在捕获处累加，经维护端点透出。
 */
    private void upsertIndexQuietly(String objectId, String name, String description,
                                    String owner, String visibility) {
        try {
            semanticIndex.upsert(objectId, name, description, owner, visibility);
        } catch (Exception e) {
            indexFailureCounter.onWriteFailure();
            log.error("语义索引写入失败（元数据已落库不受影响，可按台账重建）objectId={}: {}",
                    objectId, e.getMessage());
        }
    }

 /**
 * 删除时同步摘除向量点的静默封装：失败只记日志并计数，
 * 不推翻删除事实；残留点由重建入口对账清理。
 */
    private void deleteIndexQuietly(String objectId) {
        try {
            semanticIndex.deleteByObjectId(objectId);
        } catch (Exception e) {
            indexFailureCounter.onDeleteFailure();
            log.error("语义索引删除失败（软删已生效，残留点由重建对账清理）objectId={}: {}",
                    objectId, e.getMessage());
        }
    }

    private DataObjectRow requireVisible(String objectId) {
        DataObjectRow row = objectMapper.getById(objectId);
        if (row == null || !"ACTIVE".equals(row.status())) {
            throw new ObjectStoreExceptions.ObjectNotFoundException(objectId);
        }
        return row;
    }

    private DataObjectVersionRow requireActiveVersion(String objectId) {
        DataObjectVersionRow row = versionMapper.getActive(objectId);
        if (row == null) {
            throw new ObjectStoreExceptions.NoActiveVersionException(objectId);
        }
        return row;
    }

    private DataObjectVersionRow requireVersion(String objectId, int version) {
        DataObjectVersionRow row = versionMapper.get(objectId, version);
        if (row == null) {
            throw new ObjectStoreExceptions.ObjectNotFoundException(objectId + " v" + version);
        }
        return row;
    }

 /**
 * 断言汇总现算，结果不落库。path 为当前依赖链上的对象集合（本方法内会把
 * 本对象加进去再评 depends_on，自依赖即环）；depth 为本对象在链上的深度（根=0）；
 * memo 为本请求内的按 object_id 记忆化（list 过滤与卡投影共用同一份）。
 * 未登记断言=NO_ASSERTIONS；各条独立判定后全过=PASS、部分=PARTIAL、全不过=FAIL。
 * details 非 null 时收根对象的逐条详单（GetAvailabilityAssertions 用）。
 */
    private AssertionStatus statusOf(String objectId, Set<String> path, int depth,
                                     Map<String, AssertionStatus> memo, List<AssertionOutcome> details) {
        AssertionStatus cached = memo.get(objectId);
        if (cached != null) {
            return cached;
        }
        DataObjectRow row = objectMapper.getById(objectId);
        if (row == null || !"ACTIVE".equals(row.status())) {
 // 依赖对象的存在性在单条判定层拦（dependency_missing）；这里是防御性拦截，按 FAIL 记忆化防重复穿透
            memo.put(objectId, AssertionStatus.FAIL);
            return AssertionStatus.FAIL;
        }
        List<AssertionSpec> specs = Jsons.readAssertions(row.assertionsJson());
        if (specs.isEmpty()) {
            memo.put(objectId, AssertionStatus.NO_ASSERTIONS);
            return AssertionStatus.NO_ASSERTIONS;
        }
        DataObjectVersionRow active = versionMapper.getActive(objectId);
        Set<String> down = new HashSet<>(path);
        down.add(objectId);
        boolean anyPass = false;
        boolean anyFail = false;
        for (AssertionSpec spec : specs) {
            AssertionOutcome outcome = evaluate(spec, active, down, depth, memo);
            if (outcome.passed()) {
                anyPass = true;
            } else {
                anyFail = true;
            }
            if (depth == 0 && details != null) {
                details.add(outcome);
            }
        }
        AssertionStatus status = anyPass ? (anyFail ? AssertionStatus.PARTIAL : AssertionStatus.PASS)
                : AssertionStatus.FAIL;
        memo.put(objectId, status);
        return status;
    }

 /**
 * 断言逐条判定。coverage_end_at_or_after 比 ACTIVE 版本 coverage_end（通过只说明覆盖终点到了
 * 指定日，不代表中间没有空洞——连续性看 freshness）；row_count_at_least 比 ACTIVE 版本
 * row_count；depends_on_objects_pass 逐个依赖对象递归汇总，任一依赖非 PASS 即本条不通过
 * （环=cycle_detected、超深=depth_limit、依赖缺失=dependency_missing，均只判这一条、
 * 同对象其余断言继续算）；认不出的类型=unknown_type。path 已含本对象。
 */
    private AssertionOutcome evaluate(AssertionSpec spec, DataObjectVersionRow active, Set<String> path,
                                      int depth, Map<String, AssertionStatus> memo) {
        String type = spec.type() == null ? "" : spec.type();
        switch (type) {
            case "coverage_end_at_or_after" -> {
                String end = active == null ? null : active.coverageEnd();
                boolean ok = end != null && !end.isBlank()
                        && spec.dateValue() != null && !spec.dateValue().isBlank()
                        && end.compareTo(spec.dateValue()) >= 0;
                return new AssertionOutcome(spec, ok, "coverage_end=" + (end == null ? "" : end),
                        ok ? "" : "coverage_end 未达到断言日");
            }
            case "row_count_at_least" -> {
                long actual = active == null ? 0 : active.rowCount();
                boolean ok = actual >= spec.countValue();
                return new AssertionOutcome(spec, ok, "row_count=" + actual, ok ? "" : "row_count 未达到断言值");
            }
            case "depends_on_objects_pass" -> {
                List<String> deps = spec.dependsOn() == null ? List.of() : spec.dependsOn();
                StringBuilder actual = new StringBuilder();
                String reason = "";
                boolean allPass = !deps.isEmpty();
                for (String dep : deps) {
                    if (actual.length() > 0) {
                        actual.append(", ");
                    }
                    if (path.contains(dep)) {
                        actual.append(dep).append("=CYCLE");
                        allPass = false;
                        if (reason.isEmpty()) {
                            reason = "cycle_detected";
                        }
                        continue;
                    }
                    DataObjectRow depRow = objectMapper.getById(dep);
                    if (depRow == null || !"ACTIVE".equals(depRow.status())
                            || versionMapper.getActive(dep) == null) {
                        actual.append(dep).append("=MISSING");
                        allPass = false;
                        if (reason.isEmpty()) {
                            reason = "dependency_missing";
                        }
                        continue;
                    }
                    if (depth >= MAX_DEPENDS_DEPTH) {
                        actual.append(dep).append("=DEPTH_LIMIT");
                        allPass = false;
                        if (reason.isEmpty()) {
                            reason = "depth_limit";
                        }
                        continue;
                    }
                    AssertionStatus depStatus = statusOf(dep, path, depth + 1, memo, null);
                    actual.append(dep).append("=").append(depStatus.name());
                    if (depStatus != AssertionStatus.PASS) {
                        allPass = false;
                        if (reason.isEmpty()) {
                            reason = "dependency_not_pass";
                        }
                    }
                }
                return new AssertionOutcome(spec, allPass, actual.toString(), allPass ? "" : reason);
            }
            default -> {
                return new AssertionOutcome(spec, false, "", "unknown_type");
            }
        }
    }

 /** 三个日期过滤条件的格式从轻校验；不合法直接 INVALID_ARGUMENT（与库内 TEXT 比较的口径一致）。 */
    private static void validateFilterDates(DataObjectMapper.ListFilters filters) {
        for (String d : new String[]{filters.coverageStartFrom(), filters.coverageEndTo(), filters.freshnessSince()}) {
            if (d != null && !d.isBlank() && !FILTER_DATE.matcher(d).matches()) {
                throw new ObjectStoreExceptions.InvalidArgumentException("日期过滤条件须为 YYYY-MM-DD: " + d);
            }
        }
    }

 /** ReadObjectData 游标：partIndex:byteOffset（如 "3:1048576"）；空/空白=首页 (1, 0)。 */
    private static long[] decodeReadCursor(String token) {
        if (token == null || token.isBlank()) {
            return new long[]{1, 0};
        }
        int colon = token.indexOf(':');
        if (colon <= 0) {
            throw new ObjectStoreExceptions.InvalidArgumentException("page_token 非法: " + token);
        }
        try {
            long part = Long.parseLong(token.substring(0, colon));
            long offset = Long.parseLong(token.substring(colon + 1));
            if (part < 1 || offset < 0) {
                throw new NumberFormatException(token);
            }
            return new long[]{part, offset};
        } catch (NumberFormatException e) {
            throw new ObjectStoreExceptions.InvalidArgumentException("page_token 非法: " + token);
        }
    }

    private static String encodeReadCursor(long partIndex, long byteOffset) {
        return partIndex + ":" + byteOffset;
    }

    /**
     * 追加事务失败并释放行锁之后：再加锁读版本行，删除序号大于已记录 part 数的文件。
     * 并发已经提交的更高序号会反映在版本行里，不会被删掉。
     */
    private void deleteUnrecordedParts(String objectId) {
        try {
            tx.executeWithoutResult(status -> {
                objectMapper.lockById(objectId);
                DataObjectVersionRow current = versionMapper.getActive(objectId);
                if (current == null || current.contentPath() == null) {
                    return;
                }
                int recorded = current.partCount();
                for (String file : contentStore.listPartFileNames(current.contentPath())) {
                    java.util.regex.Matcher matcher = PART_FILE.matcher(file);
                    if (matcher.matches() && Integer.parseInt(matcher.group(1)) > recorded) {
                        contentStore.deletePartQuietly(current.contentPath(), file);
                    }
                }
            });
        } catch (RuntimeException cleanup) {
            log.warn("追加失败后清理未入账 part 未完成 objectId={}: {}", objectId, cleanup.getMessage());
        }
    }

    /**
     * 查询路径惰性补算：两列都是空才重算。已经写过（含空串日期）的版本不再动。
     */
    public void recomputeContinuousCompleteIfBlank(String objectId) {
        DataObjectVersionRow active = versionMapper.getActive(objectId);
        if (active == null) {
            return;
        }
        if (active.continuousCompleteDate() != null || active.hasGapAfterWatermark() != null) {
            return;
        }
        recomputeContinuousComplete(objectId);
    }

    /**
     * 按补数计划日重算连续完整交易日两列。覆盖区间内没有预期交易日、或没有任何已到齐日时，
     * 日期写成空、缺口写成假。
     */
    public void recomputeContinuousComplete(String objectId) {
        DataObjectRow object = objectMapper.getById(objectId);
        DataObjectVersionRow active = requireActiveVersion(objectId);
        if (object == null) {
            throw new ObjectStoreExceptions.ObjectNotFoundException(objectId);
        }
        List<BackfillDayMapper.DayRow> days;
        String genTask = object.genTask();
        if (genTask == null || genTask.isBlank()) {
            days = List.of();
        } else if (!backfillDayMapper.tableExists()) {
            days = List.of();
        } else {
            String start = active.coverageStart() == null ? "" : active.coverageStart();
            String end = active.coverageEnd() == null ? "" : active.coverageEnd();
            days = backfillDayMapper.listInCoverage(genTask, start, end);
        }
        String completeDate = "";
        boolean gap = false;
        if (!days.isEmpty()) {
            java.util.Set<String> arrived = new HashSet<>();
            for (BackfillDayMapper.DayRow day : days) {
                if ("SUCCEEDED".equals(day.status())) {
                    arrived.add(day.tradeDate());
                }
            }
            if (!arrived.isEmpty()) {
                for (BackfillDayMapper.DayRow day : days) {
                    if (!arrived.contains(day.tradeDate())) {
                        break;
                    }
                    completeDate = day.tradeDate();
                }
                if (completeDate.isEmpty()) {
                    completeDate = "";
                } else {
                    boolean afterComplete = false;
                    for (BackfillDayMapper.DayRow day : days) {
                        if (day.tradeDate().compareTo(completeDate) > 0 && !arrived.contains(day.tradeDate())) {
                            afterComplete = true;
                            break;
                        }
                    }
                    gap = afterComplete;
                }
            }
        }
        versionMapper.updateContinuousComplete(objectId, active.version(), completeDate, gap);
    }

    void recomputeContinuousCompleteQuietly(String objectId) {
        try {
            recomputeContinuousComplete(objectId);
        } catch (RuntimeException e) {
            log.warn("连续完整交易日重算失败 objectId={}: {}", objectId, e.getMessage());
        }
    }

 /** ds_ 加 8 位十六进制小写；撞库重取，8 次仍撞视为异常。 */
    private String generateId() {
        for (int i = 0; i < 8; i++) {
            byte[] bytes = new byte[4];
            RANDOM.nextBytes(bytes);
            StringBuilder sb = new StringBuilder("ds_");
            for (byte b : bytes) {
                sb.append(String.format("%02x", b));
            }
            if (objectMapper.getById(sb.toString()) == null) {
                return sb.toString();
            }
        }
        throw new IllegalStateException("对象 id 生成连续撞库，请重试");
    }

    private static String maxCoverageEnd(String oldEnd, String dataEnd) {
        if (dataEnd == null) {
            return oldEnd;
        }
        if (oldEnd == null || oldEnd.isBlank() || dataEnd.compareTo(oldEnd) > 0) {
            return dataEnd;
        }
        return oldEnd;
    }

    private static String persistVisibility(RegisterCommand cmd) {
        if ("system".equals(cmd.sourceType())) {
            return world.willfrog.datafrog.server.objectdata.domain.Visibility.PUBLIC.value();
        }
        String visibility = cmd.visibility();
        if (world.willfrog.datafrog.server.objectdata.domain.Visibility.PUBLIC.value().equals(visibility)
                || world.willfrog.datafrog.server.objectdata.domain.Visibility.PENDING_PUBLIC.value()
                .equals(visibility)) {
            throw new ObjectStoreExceptions.InvalidArgumentException(
                    "用户对象不能在登记时写成公开或待审公开，须经属主申请和管理员审核");
        }
        return visibility;
    }

    private DataObjectRow toRow(RegisterCommand cmd, String id, long now) {
        return new DataObjectRow(id, cmd.name(), cmd.description(), cmd.sourceType(), cmd.owner(),
                persistVisibility(cmd),
                Jsons.writeRefs(cmd.semanticRefs()), cmd.coverageScope(), cmd.frequency(), cmd.genMethod(),
                cmd.genTask() == null ? "" : cmd.genTask(), Jsons.writeStringArray(cmd.inputs()),
                Jsons.writeStringArray(cmd.primaryKey()),
                Jsons.writeAssertions(cmd.assertions() == null ? List.of() : cmd.assertions()),
                cmd.adjustment(), cmd.ccy(), 1,
                cmd.exportFormat() == null || cmd.exportFormat().isEmpty() ? "csv" : cmd.exportFormat(),
                cmd.compression() == null || cmd.compression().isEmpty() ? "none" : cmd.compression(),
                "ACTIVE", now, now, cmd.retentionDays(), cmd.versionKeepLast(), null);
    }

    private DataObject toDomain(DataObjectRow row) {
        return new DataObject(row.id(), row.name(), row.description(),
                world.willfrog.datafrog.server.objectdata.domain.SourceType.fromValue(row.sourceType()),
                row.owner(),
                world.willfrog.datafrog.server.objectdata.domain.Visibility.fromValue(row.visibility()),
                Jsons.readRefs(row.semanticRefsJson()), row.coverageScope(),
                world.willfrog.datafrog.server.objectdata.domain.Frequency.fromValue(row.frequency()),
                world.willfrog.datafrog.server.objectdata.domain.GenMethod.fromValue(row.genMethod()),
                row.genTask(), Jsons.readStringArray(row.inputsJson()),
                Jsons.readStringArray(row.primaryKeyJson()),
                Jsons.readAssertions(row.assertionsJson() == null ? "[]" : row.assertionsJson()),
                row.adjustment() == null ? null
                        : world.willfrog.datafrog.server.objectdata.domain.Adjustment.fromValue(row.adjustment()),
                row.ccy() == null ? null
                        : world.willfrog.datafrog.server.objectdata.domain.Ccy.fromValue(row.ccy()),
                row.currentVersion(), row.exportFormat(), row.compression(), row.status(),
                row.createdAt(), row.updatedAt(), row.retentionDays(), row.versionKeepLast());
    }
}
