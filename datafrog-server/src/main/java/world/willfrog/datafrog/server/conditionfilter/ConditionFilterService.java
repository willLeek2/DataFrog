package world.willfrog.datafrog.server.conditionfilter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import world.willfrog.datafrog.server.httpapi.VisibilityGuard;
import world.willfrog.datafrog.server.objectdata.domain.AssertionStatus;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectMapper;
import world.willfrog.datafrog.server.objectdata.service.ContentStorageService;
import world.willfrog.datafrog.server.objectdata.service.DataObjectRegistryService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 条件筛选的执行段。改前没有：需求把「一句话条件解析成结构化清单、
 * 用户确认、确认后按口径查询并计算」描述成三段动作，方案落成两个端点，本类承担执行端点的
 * 求值；解析端点要新增大模型聊天调用，编码，与本段互不阻塞。
 *
 * 执行语义按方案五条（bob 必写句展开）：
 * - 语义名找对象用字段等值匹配（04 过滤组的 filter_field_name 同一条 SQL），不是名字前缀；
 * 同一个数据对象在一次执行里只读取一次内容，再在读到的内容上对整个股票池求值。
 * - 一个语义名挂到多个对当前用户可见的对象时，相关标的未命中，原因「挂靠对象不唯一」。
 * - 缺省的口径日期用该对象的 coverage_end；断言未过或覆盖不到该日期的未命中，
 * 不把有空洞的日子当成有值。
 * - 算子本轮写死一组：等于、大于、大于等于、小于、小于等于；清单外的算子按未命中处理。
 * - 可见性逐对象生效，但 frog 对「存在但不可见回 403 还是 404」拍板之前，未命中原因
 * 不写「对象不可见」，与「没有挂靠对象」同一句表述——不给人拿股票池探测对象是否存在。
 *
 * 方案没逐字写到的读法（解释性决定，送节点 c 审查时逐条列明）：
 * - 列映射：semantic_name 与数据的列名等值——parquet 列名即写入时 CSV 表头列名
 * （writePart 原样保留），与「语义定义就是字段级语义单元」的 04 注释同口径。
 * - 标的列：对象登记的主键首列（01 契约既有字段，不自造列名约定）；主键空或首列不在
 * 表头，该对象上所有标的未命中。
 * - 日期列：表头中名为 trade_date 或 date 的首列（主仓库数据集惯例列名）；条件带
 * time_scope 而对象没有日期列时，相关标的未命中。
 * - 命中判定：条件在标的行集合（time_scope 过滤后）里存在满足的行即算该条件满足；
 * 命中值取满足行里日期列最大（最新）一行的值，没有日期列时取首个满足行。
 * 比较与日期归一化下推到 DuckDB：isfinite(TRY_CAST(...)) 排除 NaN；日期兼容
 * YYYY-MM-DD、YYYYMMDD、13 位毫秒。文本条件保留「等于」。
 * - 断言状态：FAIL 与 PARTIAL 算「断言未过」；NO_ASSERTIONS 没有断言可谈未过，放行。
 */
@Service
public class ConditionFilterService {

    private static final Logger log = LoggerFactory.getLogger(ConditionFilterService.class);

 /** 本轮写死的五个算子（方案原文写法，中文词）。 */
    private static final String OP_EQ = "等于";
    private static final String OP_GT = "大于";
    private static final String OP_GTE = "大于等于";
    private static final String OP_LT = "小于";
    private static final String OP_LTE = "小于等于";

 /** 执行请求（HTTP 反序列化用 Jackson，键名 camelCase 与 02/05 既有 HTTP 体一致）。 */
    public record TimeScope(String from, String to) {
    }

    public record ConditionItem(String semanticName, String operator, String value, TimeScope timeScope) {
    }

    public record ExecuteCommand(List<ConditionItem> conditions, List<String> symbolPool, String asOf) {
    }

 /** 命中明细：命中时每个条件给一行满足记录。 */
    public record MatchedValue(String semanticName, String value, String date) {
    }

    public record Hit(String symbol, List<MatchedValue> matched) {
    }

    public record Miss(String symbol, String reason) {
    }

    public record ExecuteResult(List<Hit> hits, List<Miss> misses) {
    }

 /** 一个语义名解析出的对象与其内容路径；级失败时只带原因。 */
    private record ResolvedObject(String failureReason, DataObjectRegistryService.CardView card,
                                  String contentPath, List<String> header,
                                  String symbolColumn, String dateColumn) {
    }

    private final DataObjectRegistryService registry;
    private final ContentStorageService contentStore;
    private final VisibilityGuard visibilityGuard;

    public ConditionFilterService(DataObjectRegistryService registry, ContentStorageService contentStore,
                                  VisibilityGuard visibilityGuard) {
        this.registry = registry;
        this.contentStore = contentStore;
        this.visibilityGuard = visibilityGuard;
    }

 /**
 * 执行一次条件筛选。请求级校验（池子非空、清单非空、as_of 格式）归 controller，
 * 这里只做业务求值；所有对象级与标的级的问题都落 misses 原因，不抛 HTTP 错误
 * 「逐条如实标注」是方案对 misses 的要求。
 */
    public ExecuteResult execute(String userId, ExecuteCommand cmd) {
 // 语义名去重解析：同一个语义名只查一次对象，结果给所有引用它的条件共用
        Map<String, ResolvedObject> resolved = new LinkedHashMap<>();
        for (ConditionItem item : cmd.conditions()) {
            if (!resolved.containsKey(item.semanticName())) {
                resolved.put(item.semanticName(), resolveObject(userId, item.semanticName(), cmd.asOf()));
            }
        }

        List<Hit> hits = new ArrayList<>();
        List<Miss> misses = new ArrayList<>();
 // 股票池按集合语义处理：重复标的只求值一次、只出一条结论（保首次出现顺序）
        for (String symbol : new java.util.LinkedHashSet<>(cmd.symbolPool())) {
            evaluateSymbol(symbol, cmd.conditions(), resolved, hits, misses);
        }
        return new ExecuteResult(List.copyOf(hits), List.copyOf(misses));
    }

 /**
 * 按语义名解析挂靠对象（字段等值，进程内走服务层过滤面），先过可见性再数个数：
 * 零个或多个都算解析失败。可见性滤掉的不单独表述（方案：不写「对象不可见」）。
 */
    private ResolvedObject resolveObject(String userId, String semanticName, String asOf) {
        List<DataObjectRegistryService.CardView> visible = new ArrayList<>();
        DataObjectMapper.ListFilters filters = new DataObjectMapper.ListFilters(
                null, semanticName, null, null, null, null, userId);
        for (DataObjectRegistryService.CardView card : registry.list(filters, null, Integer.MAX_VALUE, 0).cards()) {
            if (visibilityGuard.isReadable(card.object().owner(), userId,
                    card.object().visibility().value(), card.object().sourceType().value())) {
                visible.add(card);
            }
        }
        if (visible.isEmpty()) {
            return new ResolvedObject("没有挂靠对象", null, null, null, null, null);
        }
        if (visible.size() > 1) {
            return new ResolvedObject("挂靠对象不唯一", null, null, null, null, null);
        }
        DataObjectRegistryService.CardView card = visible.get(0);
        try {
            String objectFailure = checkObjectUsable(card, asOf);
            if (objectFailure != null) {
                return new ResolvedObject(objectFailure, card, null, null, null, null);
            }
            String contentPath = registry.activeContentPath(card.object().id());
            List<String> header = contentStore.parquetColumns(contentPath);
            List<String> primaryKey = card.object().primaryKey();
            String keyColumn = primaryKey == null || primaryKey.isEmpty() ? null : primaryKey.get(0);
            if (keyColumn != null && !header.contains(keyColumn)) {
                keyColumn = null;
            }
            String dateColumn = null;
            for (String candidate : List.of("trade_date", "date")) {
                if (header.contains(candidate)) {
                    dateColumn = candidate;
                    break;
                }
            }
            return new ResolvedObject(null, card, contentPath, header, keyColumn, dateColumn);
        } catch (Exception e) {
            log.warn("条件筛选读取对象数据失败 objectId={}: {}", card.object().id(), e.getMessage());
            return new ResolvedObject("对象数据读取失败: " + e.getMessage(), card, null, null, null, null);
        }
    }

 /**
 * 对象级前置检查（freshness 与断言，04 的服务实现进程内直调；一次 freshness 同时
 * 拿断言汇总与覆盖末端）：断言 FAIL/PARTIAL 未过；as_of 非空时要求 coverage_end
 * 达到该日期（缺省口径=各对象最新覆盖，天然满足不比较）。返回失败原因，null=可用。
 */
    private String checkObjectUsable(DataObjectRegistryService.CardView card, String asOf) {
        DataObjectRegistryService.FreshnessView freshness = registry.freshness(card.object().id());
        if (freshness.assertionStatus() == AssertionStatus.FAIL
                || freshness.assertionStatus() == AssertionStatus.PARTIAL) {
            return "断言未过";
        }
        if (asOf != null && !asOf.isBlank()) {
            String coverageEnd = freshness.coverageEnd();
            if (coverageEnd == null || coverageEnd.isBlank() || coverageEnd.compareTo(asOf) < 0) {
                return "覆盖日期不足";
            }
        }
        return null;
    }

 /** 单个标的的求值：逐条件推进，首个不满足即记 miss；全部满足记 hit。 */
    private void evaluateSymbol(String symbol, List<ConditionItem> conditions,
                                Map<String, ResolvedObject> resolved, List<Hit> hits, List<Miss> misses) {
        List<MatchedValue> matched = new ArrayList<>();
        for (ConditionItem item : conditions) {
            ResolvedObject object = resolved.get(item.semanticName());
            if (object.failureReason() != null) {
                misses.add(new Miss(symbol, item.semanticName() + ": " + object.failureReason()));
                return;
            }
            EvalOutcome eval = evaluateCondition(symbol, item, object);
            if (eval.failure() != null) {
                misses.add(new Miss(symbol, eval.failure()));
                return;
            }
            matched.add(new MatchedValue(item.semanticName(), eval.value(), eval.date()));
        }
        hits.add(new Hit(symbol, List.copyOf(matched)));
    }

    private record EvalOutcome(String failure, String value, String date) {
    }

 /**
 * 单条件求值下推到 DuckDB。标的行集合（time_scope 过滤后）里存在满足行=通过。
 */
    private EvalOutcome evaluateCondition(String symbol, ConditionItem item, ResolvedObject object) {
        String operator = item.operator();
        if (!isSupportedOperator(operator)) {
            return new EvalOutcome("条件不成立: " + item.semanticName()
                    + " 算子不支持（本轮写死: 等于/大于/大于等于/小于/小于等于）: " + operator, null, null);
        }
        if (object.symbolColumn() == null) {
            return new EvalOutcome(item.semanticName() + ": 对象没有可用的标的列（主键首列不在数据表头）",
                    null, null);
        }
        boolean hasTimeScope = item.timeScope() != null
                && ((item.timeScope().from() != null && !item.timeScope().from().isBlank())
                || (item.timeScope().to() != null && !item.timeScope().to().isBlank()));
        if (hasTimeScope && object.dateColumn() == null) {
            return new EvalOutcome(item.semanticName() + ": 对象没有日期列，条件带时间范围无法求值",
                    null, null);
        }
        if (!object.header().contains(item.semanticName())) {
            return new EvalOutcome(item.semanticName() + ": 数据表头里没有这个语义名的列", null, null);
        }
        String from = hasTimeScope ? item.timeScope().from() : null;
        String to = hasTimeScope ? item.timeScope().to() : null;
        ContentStorageService.ConditionEval eval = contentStore.evaluateCondition(
                object.contentPath(), object.symbolColumn(), symbol, item.semanticName(),
                operator, item.value(), object.dateColumn(), from, to);
        if (eval.symbolRowCount() == 0) {
            return new EvalOutcome("条件不成立: 标的 " + symbol + " 在对象里没有行", null, null);
        }
        if (hasTimeScope && eval.scopedRowCount() == 0) {
            return new EvalOutcome("条件不成立: 标的 " + symbol + " 在时间范围内没有行", null, null);
        }
        if (eval.value() == null) {
            return new EvalOutcome("条件不成立: " + item.semanticName() + " " + operator + " " + item.value(),
                    null, null);
        }
        return new EvalOutcome(null, eval.value(), eval.date());
    }

    private static boolean isSupportedOperator(String operator) {
        return OP_EQ.equals(operator) || OP_GT.equals(operator) || OP_GTE.equals(operator)
                || OP_LT.equals(operator) || OP_LTE.equals(operator);
    }

}