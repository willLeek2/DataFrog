package world.willfrog.datafrog.server.objectdata.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.duckdb.DuckDBConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import world.willfrog.datafrog.server.objectdata.service.ObjectStoreExceptions.ConventionViolationException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 内容存储：CSV 进、Parquet part 落盘、两级校验和、CSV 导出。
 *
 * 存储形态：数据根（datafrog.objectstore.data-root，默认 data/objectstore）下按
 * <object_id>/v<version>/part-<六位序号>.parquet 分 part 存放；part 文件一旦写入永不改写，
 * 追加只新增 part（不可变快照的文件层落地）。全部列按 VARCHAR 存（v1 简化）：
 * 缺失三态（NA/NULL/PENDING 占位字符串）因此可以原样穿透存储，
 * 类型化与数值校验由生产侧负责。
 *
 * 校验和口径：每个 part 落盘时算自己的 sha256（写入后不变）；
 * 版本行 content_checksum = 当前全部 part 按文件名升序拼接的 sha256（随追加重算）；
 * 导出 aggregate_checksum = 导出分片逐片解压、按文件名升序依序拼接的 sha256
 * （与版本行 checksum 公式相同、文件集不同，不必相等）。
 *
 * 导出：UTF-8、RFC 4180、首行表头、LF、无 BOM；日期样列自动附
 * YYYYMMDD 伴随列（若原表头已有同名伴随列则跳过）；单文件超上限则分片，每片独立带表头；声明 zip 时逐片打 zip；
 * 另附字段说明附表。单片上限 100 万数据行（表头不算一行），写出到临时目录后原子替换对外目录。
 *
 * DuckDB 进程内持有一根根连接，内存上限 512MB；每次查询 duplicate() 派生线程私有连接，用完关闭。
 * 中文字段名与单位的登记由生产侧负责，附表先留空列并注明去向。
 */
@Service
public class ContentStorageService {

    private static final Logger log = LoggerFactory.getLogger(ContentStorageService.class);

    static final long EXPORT_SHARD_MAX_ROWS = 1_000_000L;
    static final String DUCKDB_MEMORY_LIMIT = "512MB";

    private static final Pattern DATE_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern COMPACT_DATE_PATTERN = Pattern.compile("^\\d{8}$");
    private static final Pattern EPOCH_MILLIS_PATTERN = Pattern.compile("^\\d{13}$");
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter ISO_DATE_FORMAT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter COMPACT_DATE_FORMAT =
            DateTimeFormatter.ofPattern("uuuuMMdd").withResolverStyle(ResolverStyle.STRICT);
    private static final int MIN_EPOCH_YEAR = 1970;
    private static final int MAX_EPOCH_YEAR = 2100;
    private static final Pattern PART_FILE = Pattern.compile("^part-\\d{6}\\.parquet$");
    private static final String STAGING_DIR = ".incoming";

 /** 数据根目录（相对工作目录或绝对路径，由部署环境决定）。 */
    private final String dataRoot;
    private final boolean requireSeparateProcessVolume;
    private volatile DuckDBConnection rootConnection;

    public ContentStorageService(
            @Value("${datafrog.objectstore.data-root:data/objectstore}") String dataRoot,
            @Value("${datafrog.objectstore.require-separate-process-volume:false}") boolean requireSeparateProcessVolume) {
        this.dataRoot = dataRoot;
        this.requireSeparateProcessVolume = requireSeparateProcessVolume;
    }

    @PostConstruct
    void verifyDataRootVolume() {
        try {
            Path root = Path.of(dataRoot).toAbsolutePath().normalize();
            Files.createDirectories(root);
            Path staging = root.resolve(STAGING_DIR);
            Files.createDirectories(staging);
            if (!Files.getFileStore(root).equals(Files.getFileStore(staging))) {
                throw new IllegalStateException("数据根与暂存目录不在同一 FileStore: " + root + " / " + staging);
            }
            if (requireSeparateProcessVolume) {
                Path processRoot = Path.of("").toAbsolutePath().normalize();
                if (Files.getFileStore(root).equals(Files.getFileStore(processRoot))) {
                    throw new IllegalStateException("数据根与进程工作目录在同一 FileStore: " + root);
                }
            }
            log.info("数据根与暂存目录同卷核验通过: {}", root);
        } catch (IOException e) {
            throw new IllegalStateException("校验数据根 FileStore 失败: " + dataRoot, e);
        }
        openRootConnection();
    }

    @PreDestroy
    void closeRootConnection() {
        DuckDBConnection root = rootConnection;
        rootConnection = null;
        if (root != null) {
            try {
                root.close();
            } catch (SQLException ignored) {
            }
        }
    }

 /** 单个 part 的落盘事实。 */
    public record StoredPart(String fileName, String sha256, long rowCount) {
    }

    /** 事务外写出的同卷暂存 part，文件名不以 `.parquet` 结尾。 */
    public record PendingPart(Path tempFile, String sha256, long rowCount) {
    }

 /** 导出结果：分片按文件名升序；aggregateChecksum 为逐片解压后拼接的 sha256。 */
    public record ExportShard(String fileName, long byteSize, String sha256) {
    }

    public record ExportResult(String exportDir, List<ExportShard> shards, String aggregateChecksum,
                               String fieldNotesFile) {
    }

    /**
     * 把 CSV 写成同卷暂存 parquet。不加锁、不分配序号、不改版本行。
     * 暂存文件名不以 `.parquet` 结尾，读方 {@link #listParquetFiles} 看不到它。
     */
    public PendingPart writePendingPart(byte[] csvContent) {
        Path staging = stagingDir();
        try {
            Files.createDirectories(staging);
        } catch (IOException e) {
            throw new IllegalStateException("创建暂存目录失败: " + staging, e);
        }
        Path tempFile = staging.resolve(UUID.randomUUID().toString());
        Path csvTemp = writeTempCsv(csvContent);
        try (Connection conn = duckdb()) {
            execUpdate(conn, "COPY (SELECT * FROM " + readCsv(csvTemp) + ") TO " + sqlString(tempFile)
                    + " (FORMAT PARQUET)");
            long rows = queryLong(conn, "SELECT count(*) FROM read_parquet(" + sqlString(tempFile) + ")");
            String sha = sha256Of(tempFile);
            return new PendingPart(tempFile, sha, rows);
        } catch (SQLException e) {
            deleteQuietly(tempFile);
            throw new ConventionViolationException("CSV 内容无法解析落盘: " + e.getMessage());
        } finally {
            deleteQuietly(csvTemp);
        }
    }

    /** 持锁短事务内把暂存文件原子改名为 `part-NNNNNN.parquet`。 */
    public StoredPart commitPart(String contentPath, PendingPart pending, int seq) {
        Path versionDir = versionDir(contentPath);
        try {
            Files.createDirectories(versionDir);
        } catch (IOException e) {
            throw new IllegalStateException("创建版本目录失败: " + versionDir, e);
        }
        String fileName = String.format("part-%06d.parquet", seq);
        Path dest = versionDir.resolve(fileName);
        try {
            Files.move(pending.tempFile(), dest, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("同卷改名失败: " + pending.tempFile() + " -> " + dest, e);
        }
        return new StoredPart(fileName, pending.sha256(), pending.rowCount());
    }

    public void deletePendingQuietly(PendingPart pending) {
        if (pending != null) {
            deleteQuietly(pending.tempFile());
        }
    }

 /** 汇总校验和：目录内全部 part 按文件名升序拼接的 sha256（流式，不整读单文件）。 */
    public String aggregateChecksum(Path versionDir) {
        MessageDigest digest = sha256Digest();
        for (Path p : listParquetFiles(versionDir)) {
            digestPart(digest, p);
        }
        return toHex(digest.digest());
    }

 /** 汇总校验和（按 contentPath 口径）。 */
    public String contentChecksum(String contentPath) {
        return aggregateChecksum(versionDir(contentPath));
    }

 /** 元数据落库失败时的尽力清理：删除整个版本目录（登记/升版的文件先于数据库写入）。 */
    public void deleteVersionDirQuietly(String contentPath) {
        Path dir = versionDir(contentPath);
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.toList()) {
                Files.deleteIfExists(p);
            }
            Files.deleteIfExists(dir);
        } catch (IOException e) {
 // 清理失败不掩盖原始异常
        }
    }

 /** 元数据落库失败时的尽力清理：只删本次追加写入的 part。 */
    public void deletePartQuietly(String contentPath, String partFile) {
        deleteQuietly(versionDir(contentPath).resolve(partFile));
    }

 /**
 * 清理执行体的存在性核验：版本目录里是否还有 parquet part。
 * 只看存在、不读内容——核验的合同是「该留的还在」，不是「内容还能解析」。
 */
    public boolean hasContentFiles(String contentPath) {
        return !listParquetFiles(versionDir(contentPath)).isEmpty();
    }

 /**
 * 物理清理：删除对象在数据根下的整个目录（全部版本内容与历次导出物）。
 * 保留策略未启用时本方法不会被调用，删除失败时静默返回，调用方随后用存在性核验把残留记成违约。
 */
    public void deleteObjectTreeQuietly(String objectId) {
        Path objectDir = Path.of(dataRoot, objectId);
        try (Stream<Path> s = Files.walk(objectDir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
 // 静默：核验记录负责把残留暴露出来
                }
            });
        } catch (IOException e) {
 // 目录不存在视为已清理
        }
    }

 /** 追加前校验：新 CSV 的列结构必须与版本首个 part 一致（追加不升版，结构变了必须升版）。 */
    public void assertSameColumns(String contentPath, byte[] csvContent) {
        List<Path> parts = listParquetFiles(versionDir(contentPath));
        if (parts.isEmpty()) {
            return;
        }
        Path csvTemp = writeTempCsv(csvContent);
        try (Connection conn = duckdb()) {
            List<String> existing = columnNames(conn, "SELECT * FROM read_parquet(" + sqlString(parts.get(0)) + ")");
            List<String> incoming = columnNames(conn, "SELECT * FROM " + readCsv(csvTemp));
            if (!existing.equals(incoming)) {
                throw new ConventionViolationException(
                        "追加的列结构与登记时不一致（结构变更须升版）: 登记=" + existing + " 追加=" + incoming);
            }
        } catch (SQLException e) {
            throw new ConventionViolationException("CSV 内容无法解析: " + e.getMessage());
        } finally {
            deleteQuietly(csvTemp);
        }
    }

 /** part 内出现的最大日期（YYYY-MM-DD），用于追加推进数据覆盖结束日期；无日期样列返回 null。 */
    public String maxDateInPart(String contentPath, String partFile) {
        return maxDateInFile(versionDir(contentPath).resolve(partFile));
    }

    public String maxDateInFile(Path part) {
        try (Connection conn = duckdb()) {
            String max = null;
            for (String col : dateLikeColumns(conn, "read_parquet(" + sqlString(part) + ")")) {
                String v = queryString(conn, "SELECT max(" + normalizedDateSql(ident(col)) + ")::VARCHAR FROM read_parquet("
                        + sqlString(part) + ")");
                if (v != null && (max == null || v.compareTo(max) > 0)) {
                    max = v;
                }
            }
            return max;
        } catch (SQLException e) {
            throw new IllegalStateException("读取 part 日期失败: " + part, e);
        }
    }

 /** 版本目录内全部 part 文件名，按文件名升序（与 content_checksum 的拼接定义同序）。 */
    public List<String> listPartFileNames(String contentPath) {
        List<String> names = new ArrayList<>();
        for (Path p : listParquetFiles(versionDir(contentPath))) {
            names.add(p.getFileName().toString());
        }
        return names;
    }

 /** 单个 part 的字节长度。 */
    public long partSize(String contentPath, String partFile) {
        try {
            return Files.size(versionDir(contentPath).resolve(partFile));
        } catch (IOException e) {
            throw new IllegalStateException("读取 part 长度失败: " + partFile, e);
        }
    }

 /** 读单个 part 自 offset 起的至多 length 字节（ReadObjectData 用；只读不写）。 */
    public byte[] readPartRange(String contentPath, String partFile, long offset, int length) {
        Path part = versionDir(contentPath).resolve(partFile);
        try (InputStream in = Files.newInputStream(part)) {
            in.skipNBytes(offset);
            return in.readNBytes(length);
        } catch (IOException e) {
            throw new IllegalStateException("读 part 数据失败: " + part, e);
        }
    }

 /**
 * 修改任务登记段的三样最小校验共用的一次性体检：
 * ① CSV 能否解析（解析失败抛 ConventionViolationException）；② 是否含日期样列
 * （dateColumns 为空即不含）；③ 覆盖起止能否算出（minDate/maxDate）。
 * 日期样列的判定与追加路径推进覆盖日期用的是同一套抽样逻辑，两处口径不分开维护。
 */
    public record CsvDateOverview(long rowCount, List<String> dateColumns, String minDate, String maxDate) {
    }

    public CsvDateOverview inspectCsvDates(byte[] csvContent) {
        Path csvTemp = writeTempCsv(csvContent);
        try (Connection conn = duckdb()) {
            String relation = readCsv(csvTemp);
            long rows = queryLong(conn, "SELECT count(*) FROM " + relation);
            List<String> dateColumns = dateLikeColumns(conn, relation);
            String min = null;
            String max = null;
            for (String col : dateColumns) {
                String normalized = normalizedDateSql(ident(col));
                String lo = queryString(conn, "SELECT min(" + normalized + ")::VARCHAR FROM " + relation);
                String hi = queryString(conn, "SELECT max(" + normalized + ")::VARCHAR FROM " + relation);
                if (lo != null && (min == null || lo.compareTo(min) < 0)) {
                    min = lo;
                }
                if (hi != null && (max == null || hi.compareTo(max) > 0)) {
                    max = hi;
                }
            }
            return new CsvDateOverview(rows, dateColumns, min, max);
        } catch (SQLException e) {
            throw new ConventionViolationException("CSV 内容无法解析: " + e.getMessage());
        } finally {
            deleteQuietly(csvTemp);
        }
    }

 /** 按文件名升序给定的 parquet part 解表结果：列名与全字符串化的行值。 */
    public record ParquetRows(List<String> header, List<String[]> rows) {
    }

 /**
 * 把按文件名升序给定的 parquet part 字节逐个解成表。
 * 入库 part 是 parquet 不是 CSV 文本，条件筛选求值前必须经这里解表，不能按文本猜。
 *
 * 与写入时同一套 DuckDB：字节先落临时文件，read_parquet 读回；值经 getString 全部
 * 字符串化（DECIMAL/DATE 等类型按 JDBC 展示形态，调用方按字符串口径求值）；列名即
 * 写入时 CSV 表头列名（writePart 原样保留）。逐 part 解、行序拼接，不合并成一次
 * 查询；part 间列名必须一致（追加路径写 part 前校验过同列序），不一致如实抛错。
 */
    public ParquetRows readParquetRows(List<byte[]> partsInOrder) {
        Path tmpDir;
        try {
            tmpDir = Files.createTempDirectory("df-condfilter-");
        } catch (IOException e) {
            throw new IllegalStateException("创建临时目录失败: " + e.getMessage(), e);
        }
        try (Connection conn = duckdb()) {
            List<String> header = null;
            List<String[]> rows = new ArrayList<>();
            for (int i = 0; i < partsInOrder.size(); i++) {
                Path partFile = tmpDir.resolve(String.format("part-%06d.parquet", i + 1));
                Files.write(partFile, partsInOrder.get(i));
                String source = "read_parquet(" + sqlString(partFile) + ")";
                List<String> columns = columnNames(conn, "SELECT * FROM " + source);
                if (header == null) {
                    header = columns;
                } else if (!header.equals(columns)) {
                    throw new IllegalStateException("part 之间列名不一致，无法合并求值: "
                            + header + " vs " + columns);
                }
                try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(
                        "SELECT * FROM " + source)) {
                    while (rs.next()) {
                        String[] row = new String[columns.size()];
                        for (int c = 0; c < columns.size(); c++) {
                            row[c] = rs.getString(c + 1);
                        }
                        rows.add(row);
                    }
                }
            }
            if (header == null) {
                throw new IllegalStateException("对象没有内容文件");
            }
            return new ParquetRows(header, rows);
        } catch (SQLException e) {
            throw new IllegalStateException("parquet part 解表失败: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new IllegalStateException("parquet part 临时文件写入失败: " + e.getMessage(), e);
        } finally {
            deleteTreeQuietly(tmpDir);
        }
    }

 /**
 * 导出目录公式（纯计算零副作用）：数据根/&lt;objectId&gt;/export/v&lt;version&gt;。
 * 导出写入（exportCsv）与 HTTP 下载通道（httpapi.ExportFileSupport）共用这一个公式来源，
 * 目录拼法只在这里维护。
 */
    public Path exportDirOf(String objectId, int version) {
        return Path.of(dataRoot, objectId, "export", "v" + version);
    }

 /**
 * 导出按 100 万数据行切分，写到临时目录后原子替换对外目录。
 */
    public ExportResult exportCsv(String objectId, int version, String contentPath,
                                  String exportFormat, String compression) {
        if (!"csv".equals(exportFormat)) {
            throw new ConventionViolationException("仅支持 csv 导出格式: " + exportFormat);
        }
        boolean zip = "zip".equals(compression);
        Path versionDir = versionDir(contentPath);
        List<Path> parts = listParquetFiles(versionDir);
        if (parts.isEmpty()) {
            throw new ConventionViolationException("该版本没有内容 part，无法导出");
        }
        Path exportDir = exportDirOf(objectId, version);
        Path parent = exportDir.getParent();
        Path incoming = parent.resolve(".incoming-v" + version + "-" + UUID.randomUUID());
        Path backup = parent.resolve(".old-v" + version + "-" + UUID.randomUUID());
        boolean published = false;
        try {
            Files.createDirectories(incoming);
            List<ExportShard> shards = new ArrayList<>();
            MessageDigest aggregate = sha256Digest();
            try (Connection conn = duckdb()) {
                String parquetList = parquetList(parts);
                String select = exportSelect(conn, parquetList);
                long totalRows = queryLong(conn, "SELECT count(*) FROM read_parquet(" + parquetList + ")");
                long offset = 0;
                int shardIndex = 0;
                // 分片导出依赖 DuckDB 默认保持读取顺序，按相同文件序列分段 LIMIT/OFFSET
                do {
                    shardIndex++;
                    String csvName = String.format("data-%06d.csv", shardIndex);
                    Path csvFile = incoming.resolve(csvName);
                    execUpdate(conn, "COPY (" + select + " LIMIT " + EXPORT_SHARD_MAX_ROWS + " OFFSET " + offset
                            + ") TO " + sqlString(csvFile) + " (FORMAT CSV, HEADER)");
                    try (InputStream in = Files.newInputStream(csvFile)) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) >= 0) {
                            aggregate.update(buf, 0, n);
                        }
                    }
                    String deliveredName = csvName;
                    if (zip) {
                        String zipName = String.format("data-%06d.zip", shardIndex);
                        zipSingle(csvFile, incoming.resolve(zipName));
                        Files.delete(csvFile);
                        deliveredName = zipName;
                    }
                    Path delivered = incoming.resolve(deliveredName);
                    shards.add(new ExportShard(deliveredName, Files.size(delivered), sha256Of(delivered)));
                    offset += EXPORT_SHARD_MAX_ROWS;
                } while (offset < totalRows);
            }
            String fieldNotes = writeFieldNotes(incoming, parts);
            Files.createDirectories(parent);
            if (Files.exists(exportDir)) {
                Files.move(exportDir, backup, StandardCopyOption.ATOMIC_MOVE);
            }
            Files.move(incoming, exportDir, StandardCopyOption.ATOMIC_MOVE);
            published = true;
            deleteTreeQuietly(backup);
            return new ExportResult(exportDir.toString(), shards, toHex(aggregate.digest()), fieldNotes);
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("导出 CSV 失败: " + e.getMessage(), e);
        } finally {
            if (!published) {
                deleteTreeQuietly(incoming);
                if (Files.isDirectory(backup) && !Files.exists(exportDir)) {
                    try {
                        Files.move(backup, exportDir, StandardCopyOption.ATOMIC_MOVE);
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    /** 版本目录内全部 part 的列名（与写入时 CSV 表头同序）。 */
    public List<String> parquetColumns(String contentPath) {
        List<Path> parts = listParquetFiles(versionDir(contentPath));
        if (parts.isEmpty()) {
            throw new IllegalStateException("对象没有内容文件");
        }
        try (Connection conn = duckdb()) {
            return columnNames(conn, "SELECT * FROM read_parquet(" + parquetList(parts) + ")");
        } catch (SQLException e) {
            throw new IllegalStateException("读取列名失败: " + contentPath, e);
        }
    }

    /** 条件筛选下推结果：标的行数、时间范围内行数、命中值（日期最大一行）。 */
    public record ConditionEval(long symbolRowCount, long scopedRowCount, String value, String date) {
    }

    /**
     * 参数化 DuckDB 查询。比较使用 isfinite(TRY_CAST(...))，排除 NaN。
     * 日期兼容 YYYY-MM-DD、YYYYMMDD、13 位毫秒。指定日期列时，无法解析成日期的行不进入筛选结果。
     * 文本条件保留「等于」。
     */
    public ConditionEval evaluateCondition(String contentPath, String symbolColumn, String symbol,
                                           String valueColumn, String operator, String expected,
                                           String dateColumn, String from, String to) {
        List<Path> parts = listParquetFiles(versionDir(contentPath));
        if (parts.isEmpty()) {
            return new ConditionEval(0, 0, null, null);
        }
        String source = "read_parquet(" + parquetList(parts) + ")";
        String symbolIdent = ident(symbolColumn);
        String valueIdent = ident(valueColumn);
        String dateSql = dateColumn == null ? null : normalizedDateSql(ident(dateColumn));
        try (Connection conn = duckdb()) {
            long symbolRows = countWhere(conn, source, symbolIdent + " = ?", symbol);
            String scopedWhere = symbolIdent + " = ?";
            List<String> scopedArgs = new ArrayList<>();
            scopedArgs.add(symbol);
            if (dateSql != null) {
                scopedWhere += " AND " + dateSql + " IS NOT NULL";
                if (from != null && !from.isBlank()) {
                    scopedWhere += " AND " + dateSql + " >= TRY_CAST(? AS DATE)";
                    scopedArgs.add(from);
                }
                if (to != null && !to.isBlank()) {
                    scopedWhere += " AND " + dateSql + " <= TRY_CAST(? AS DATE)";
                    scopedArgs.add(to);
                }
            }
            long scopedRows = countWhere(conn, source, scopedWhere, scopedArgs.toArray(String[]::new));
            String compareSql = compareSql(valueIdent, operator);
            if (compareSql == null) {
                return new ConditionEval(symbolRows, scopedRows, null, null);
            }
            String select = "SELECT CAST(" + valueIdent + " AS VARCHAR), "
                    + (dateSql == null ? "NULL" : dateSql + "::VARCHAR")
                    + " FROM " + source + " WHERE " + scopedWhere + " AND (" + compareSql + ")";
            if (dateSql != null) {
                select += " ORDER BY " + dateSql + " DESC NULLS LAST";
            }
            select += " LIMIT 1";
            List<String> matchArgs = new ArrayList<>(scopedArgs);
            bindCompareArgs(matchArgs, operator, expected);
            try (PreparedStatement ps = conn.prepareStatement(select)) {
                for (int i = 0; i < matchArgs.size(); i++) {
                    ps.setString(i + 1, matchArgs.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return new ConditionEval(symbolRows, scopedRows, null, null);
                    }
                    return new ConditionEval(symbolRows, scopedRows, rs.getString(1), rs.getString(2));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("条件筛选查询失败: " + contentPath, e);
        }
    }

    /** 导出 SELECT：原列 + 日期样列的 YYYYMMDD 伴随列（若原表头已有同名伴随列则跳过）。 */
    private String exportSelect(Connection conn, String parquetList) throws SQLException {
        List<String> columns = columnNames(conn, "SELECT * FROM read_parquet(" + parquetList + ")");
        Set<String> existingLower = new HashSet<>();
        for (String col : columns) {
            existingLower.add(col.toLowerCase(Locale.ROOT));
        }
        Set<String> dateCols = new HashSet<>(dateLikeColumns(conn, "read_parquet(" + parquetList + ")"));
        StringBuilder sb = new StringBuilder("SELECT ");
        for (int i = 0; i < columns.size(); i++) {
            String col = columns.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(ident(col));
            String companion = col + "_yyyymmdd";
            if (dateCols.contains(col) && !existingLower.contains(companion.toLowerCase(Locale.ROOT))) {
                sb.append(", strftime(").append(normalizedDateSql(ident(col))).append(", '%Y%m%d') AS ")
                        .append(ident(companion));
            }
        }
        return sb.append(" FROM read_parquet(").append(parquetList).append(")").toString();
    }

 /** 字段说明附表（「字段名→中文→单位」）：中文名与单位待生产侧登记后补齐。 */
    private String writeFieldNotes(Path exportDir, List<Path> parts) throws IOException {
        List<String> columns;
        try (Connection conn = duckdb()) {
            columns = columnNames(conn, "SELECT * FROM read_parquet(" + sqlString(parts.get(0)) + ")");
        } catch (SQLException e) {
            throw new IllegalStateException("读取列名失败", e);
        }
        StringBuilder sb = new StringBuilder("field_name,chinese_name,unit,note\n");
        for (String col : columns) {
            sb.append(csvField(col)).append(',')
              .append(csvField("")).append(',')
              .append(csvField("")).append(',')
              .append(csvField("中文名与单位由生产侧登记"))
              .append('\n');
        }
        String fileName = "field_notes.csv";
        Files.write(exportDir.resolve(fileName), sb.toString().getBytes(StandardCharsets.UTF_8));
        return fileName;
    }

    private static void zipSingle(Path source, Path target) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
 // 固定条目时间戳：同内容重复导出产出字节一致的 zip，便于对账
            ZipEntry entry = new ZipEntry(source.getFileName().toString());
            entry.setTime(0);
            zos.putNextEntry(entry);
            Files.copy(source, zos);
            zos.closeEntry();
        }
    }

    private Path versionDir(String contentPath) {
        return Path.of(dataRoot, contentPath);
    }

    private Path stagingDir() {
        return Path.of(dataRoot).resolve(STAGING_DIR);
    }

    private List<Path> listParquetFiles(Path versionDir) {
        if (!Files.isDirectory(versionDir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(versionDir)) {
            return s.filter(p -> PART_FILE.matcher(p.getFileName().toString()).matches())
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException("列出版本目录 part 失败: " + versionDir, e);
        }
    }

    private synchronized void openRootConnection() {
        if (rootConnection != null) {
            return;
        }
        try {
            Connection opened = DriverManager.getConnection("jdbc:duckdb:");
            DuckDBConnection duck = opened.unwrap(DuckDBConnection.class);
            try (Statement st = duck.createStatement()) {
                st.execute("SET memory_limit='" + DUCKDB_MEMORY_LIMIT + "'");
            }
            rootConnection = duck;
        } catch (SQLException e) {
            throw new IllegalStateException("打开 DuckDB 根连接失败", e);
        }
    }

    private Connection duckdb() throws SQLException {
        if (rootConnection == null) {
            openRootConnection();
        }
        return rootConnection.duplicate();
    }

    Connection openDerivedConnectionForTest() throws SQLException {
        return duckdb();
    }

    private static String normalizedDateSql(String dateIdent) {
        String text = "trim(CAST(" + dateIdent + " AS VARCHAR))";
        return "COALESCE("
                + "CASE WHEN regexp_matches(" + text + ", '^[0-9]{4}-[0-9]{2}-[0-9]{2}$') THEN TRY_CAST(" + text + " AS DATE) END, "
                + "CASE WHEN regexp_matches(" + text + ", '^[0-9]{8}$') THEN CAST(try_strptime(" + text + ", '%Y%m%d') AS DATE) END, "
                + "CASE WHEN regexp_matches(" + text + ", '^[0-9]{13}$') AND TRY_CAST(" + text + " AS BIGINT) <= 4133951999999 "
                + "THEN CAST(timezone('Asia/Shanghai', to_timestamp(TRY_CAST(" + text + " AS BIGINT) / 1000.0)) AS DATE) END"
                + ")";
    }

    private static String compareSql(String valueIdent, String operator) {
        String colFinite = "COALESCE(isfinite(TRY_CAST(" + valueIdent + " AS DOUBLE)), FALSE)";
        String expectedFinite = "COALESCE(isfinite(TRY_CAST(? AS DOUBLE)), FALSE)";
        String numeric = "isfinite(TRY_CAST(" + valueIdent + " AS DOUBLE)) AND isfinite(TRY_CAST(? AS DOUBLE))";
        String left = "TRY_CAST(" + valueIdent + " AS DOUBLE)";
        String right = "TRY_CAST(? AS DOUBLE)";
        return switch (operator) {
            case "等于" -> "(" + colFinite + " AND " + expectedFinite + " AND " + left + " = " + right
                    + ") OR (NOT (" + colFinite + ") AND trim(CAST(" + valueIdent + " AS VARCHAR)) = trim(?))";
            case "大于" -> numeric + " AND " + left + " > " + right;
            case "大于等于" -> numeric + " AND " + left + " >= " + right;
            case "小于" -> numeric + " AND " + left + " < " + right;
            case "小于等于" -> numeric + " AND " + left + " <= " + right;
            default -> null;
        };
    }

    private static void bindCompareArgs(List<String> args, String operator, String expected) {
        int copies = "等于".equals(operator) ? 3 : 2;
        for (int i = 0; i < copies; i++) {
            args.add(expected);
        }
    }

    private static long countWhere(Connection conn, String source, String where, String... args) throws SQLException {
        String sql = "SELECT count(*) FROM " + source + " WHERE " + where;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setString(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static String readCsv(Path csvTemp) {
        return "read_csv(" + sqlString(csvTemp) + ", header=true, all_varchar=true)";
    }

    private static String parquetList(List<Path> parts) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(sqlString(parts.get(i)));
        }
        return sb.append(']').toString();
    }

    private static String sqlString(Path p) {
        return "'" + p.toString().replace("'", "''") + "'";
    }

    private static String ident(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    private static String csvField(String v) {
        String escaped = v.replace("\"", "\"\"");
        return "\"" + escaped + "\"";
    }

    private static void execUpdate(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static long queryLong(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String queryString(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static List<String> columnNames(Connection conn, String fromSql) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("DESCRIBE " + fromSql)) {
            while (rs.next()) {
                names.add(rs.getString("column_name"));
            }
        }
        return names;
    }

    /**
     * 日期样列识别：抽样前 100 行，要求至少存在 1 个非空非空白值，且抽样到的全部非空非空白值均合法。
     * 任意列名支持合法 YYYY-MM-DD 公历日期；列名为 date 或以 _date 结尾时额外支持合法 YYYYMMDD
     * 与 13 位纯数字毫秒时间戳（按东八区换算且年份在 1970 至 2100 之间），避免数值指标列被误判。
     */
    private List<String> dateLikeColumns(Connection conn, String parquetSource) throws SQLException {
        String from = parquetSource;
        List<String> columns = columnNames(conn, "SELECT * FROM " + from);
        List<List<String>> sample = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            sample.add(new ArrayList<>());
        }
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT * FROM " + from + " LIMIT 100")) {
            while (rs.next()) {
                for (int i = 0; i < columns.size(); i++) {
                    sample.get(i).add(rs.getString(i + 1));
                }
            }
        }
        List<String> dateCols = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            boolean dateNamed = isDateNamedColumn(columns.get(i));
            boolean anyNonBlank = false;
            boolean allMatch = true;
            for (String v : sample.get(i)) {
                if (v == null || v.isBlank()) {
                    continue;
                }
                anyNonBlank = true;
                String trimmed = v.trim();
                boolean valid = dateNamed
                        ? (isValidIsoDate(trimmed) || isValidCompactDate(trimmed) || isValidEpochMillis(trimmed))
                        : isValidIsoDate(trimmed);
                if (!valid) {
                    allMatch = false;
                    break;
                }
            }
            if (anyNonBlank && allMatch) {
                dateCols.add(columns.get(i));
            }
        }
        return dateCols;
    }

    private static boolean isDateNamedColumn(String columnName) {
        if (columnName == null) {
            return false;
        }
        String lower = columnName.trim().toLowerCase(Locale.ROOT);
        return "date".equals(lower) || lower.endsWith("_date");
    }

    private static boolean isValidIsoDate(String trimmed) {
        if (!DATE_PATTERN.matcher(trimmed).matches()) {
            return false;
        }
        try {
            LocalDate.parse(trimmed, ISO_DATE_FORMAT);
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    private static boolean isValidCompactDate(String trimmed) {
        if (!COMPACT_DATE_PATTERN.matcher(trimmed).matches()) {
            return false;
        }
        try {
            LocalDate.parse(trimmed, COMPACT_DATE_FORMAT);
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    private static boolean isValidEpochMillis(String trimmed) {
        if (!EPOCH_MILLIS_PATTERN.matcher(trimmed).matches()) {
            return false;
        }
        try {
            long millis = Long.parseLong(trimmed);
            int year = Instant.ofEpochMilli(millis).atZone(SHANGHAI).toLocalDate().getYear();
            return year >= MIN_EPOCH_YEAR && year <= MAX_EPOCH_YEAR;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static Path writeTempCsv(byte[] content) {
        try {
            Path tmp = Files.createTempFile("df-csv-in-", ".csv");
            Files.write(tmp, content);
            return tmp;
        } catch (IOException e) {
            throw new IllegalStateException("写临时 CSV 失败", e);
        }
    }

    private static void deleteQuietly(Path p) {
        if (p != null) {
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignored) {
 // 临时文件清理失败不影响主流程
            }
        }
    }

 /** 临时目录树清理（倒序删，目录不存在视为已清理）。 */
    private static void deleteTreeQuietly(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
 // 临时文件清理失败不影响主流程
                }
            });
        } catch (IOException e) {
 // 目录不存在视为已清理
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static void digestPart(MessageDigest digest, Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                digest.update(buf, 0, n);
            }
        } catch (IOException e) {
            throw new IllegalStateException("读 part 计算校验和失败: " + file, e);
        }
    }

    private static String sha256Of(Path file) {
        MessageDigest digest = sha256Digest();
        digestPart(digest, file);
        return toHex(digest.digest());
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }
}
