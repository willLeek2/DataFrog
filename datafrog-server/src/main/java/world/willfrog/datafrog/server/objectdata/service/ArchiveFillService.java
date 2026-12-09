package world.willfrog.datafrog.server.objectdata.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import world.willfrog.datafrog.server.objectdata.domain.SemanticRef;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * 用户表格登记缺省值：调用方带来源 user、非空 CSV 字节，以及名称、说明、属主、可见性、生成方式。
 * 服务端挂靠内置通用表格定义，主键取表头全部列，无日期列时覆盖起止写成登记当日东八区日期，
 * 覆盖范围写成「通用表格」，再交给 {@link DataObjectRegistryService#register} 走现有
 * {@link ConventionValidator}。对话归档与生成任务不同：归档没有规格书声明主键，因此采用全部列。
 */
@Service
public class ArchiveFillService {

    static final SemanticRef GENERIC_TABLE_REF = new SemanticRef("generic_table", 1);
    static final String GENERIC_COVERAGE_SCOPE = "通用表格";
    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final ContentStorageService contentStore;
    private final Clock clock;

    @Autowired
    public ArchiveFillService(ContentStorageService contentStore) {
        this(contentStore, Clock.system(SHANGHAI));
    }

    ArchiveFillService(ContentStorageService contentStore, Clock clock) {
        this.contentStore = contentStore;
        this.clock = clock;
    }

    /**
     * 从 CSV 字节算出六个可缺省字段。只在来源为 user 且内容非空时由远程入口调用。
     */
    public CsvDefaults defaultsFromCsv(byte[] csv) {
        if (csv == null || csv.length == 0) {
            throw new ObjectStoreExceptions.InvalidArgumentException("csv_content 不能为空");
        }
        List<String> columns = parseHeader(csv);
        ContentStorageService.CsvDateOverview overview = contentStore.inspectCsvDates(csv);
        String today = LocalDate.now(clock).toString();
        String coverageStart;
        String coverageEnd;
        if (overview.dateColumns() == null || overview.dateColumns().isEmpty()
                || overview.minDate() == null || overview.maxDate() == null) {
            coverageStart = today;
            coverageEnd = today;
        } else {
            coverageStart = overview.minDate();
            coverageEnd = overview.maxDate();
        }
        String frequency = coverageStart.equals(coverageEnd) ? "single_period" : "daily";
        return new CsvDefaults(
                List.of(GENERIC_TABLE_REF),
                columns,
                GENERIC_COVERAGE_SCOPE,
                coverageStart,
                coverageEnd,
                frequency);
    }

    public record CsvDefaults(List<SemanticRef> semanticRefs, List<String> primaryKey, String coverageScope,
                              String coverageStart, String coverageEnd, String frequency) {
    }

    static List<String> parseHeader(byte[] csv) {
        String text = new String(csv, StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        String headerLine = firstLine(text);
        if (headerLine.isBlank()) {
            throw new ObjectStoreExceptions.InvalidArgumentException("CSV 缺少表头，无法登记列");
        }
        return splitCsvLine(headerLine);
    }

    private static String firstLine(String text) {
        StringBuilder line = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
                line.append(c);
            } else if (!inQuotes && (c == '\n' || c == '\r')) {
                break;
            } else {
                line.append(c);
            }
        }
        return line.toString();
    }

    private static List<String> splitCsvLine(String headerLine) {
        List<String> columns = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < headerLine.length(); i++) {
            char c = headerLine.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < headerLine.length() && headerLine.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(c);
                }
            } else if (c == '"') {
                inQuotes = true;
            } else if (c == ',') {
                addColumn(columns, field.toString());
                field.setLength(0);
            } else {
                field.append(c);
            }
        }
        addColumn(columns, field.toString());
        return columns;
    }

    private static void addColumn(List<String> columns, String raw) {
        String col = raw.trim();
        if (col.isBlank()) {
            throw new ObjectStoreExceptions.InvalidArgumentException("CSV 表头存在空列名");
        }
        columns.add(col);
    }
}
