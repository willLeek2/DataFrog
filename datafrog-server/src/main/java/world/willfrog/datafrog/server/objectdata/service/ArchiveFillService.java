package world.willfrog.datafrog.server.objectdata.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import world.willfrog.datafrog.server.objectdata.domain.SemanticRef;
import world.willfrog.datafrog.server.objectdata.domain.Visibility;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * 三参数归档填充：调用方只给表格序号、名称、说明。
 * 服务端挂靠内置通用表格定义，无自然主键时按登记列顺序拼接全部列，
 * 无日期列时覆盖起止写成登记当日东八区日期，属主取登录用户，可见性 private，
 * 再交给 {@link DataObjectRegistryService#register} 走现有 {@link ConventionValidator}。
 */
@Service
public class ArchiveFillService {

    static final SemanticRef GENERIC_TABLE_REF = new SemanticRef("generic_table", 1);
    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final ContentStorageService contentStore;
    private final ConversationTableSource tableSource;
    private final Clock clock;

    @Autowired
    public ArchiveFillService(ContentStorageService contentStore, ConversationTableSource tableSource) {
        this(contentStore, tableSource, Clock.system(SHANGHAI));
    }

    ArchiveFillService(ContentStorageService contentStore, ConversationTableSource tableSource, Clock clock) {
        this.contentStore = contentStore;
        this.tableSource = tableSource;
        this.clock = clock;
    }

    public DataObjectRegistryService.RegisterCommand fill(String owner, String tableId, String name,
                                                          String description) {
        if (tableId == null || tableId.isBlank()) {
            throw new ObjectStoreExceptions.InvalidArgumentException("tableId 不能为空");
        }
        if (name == null || name.isBlank()) {
            throw new ObjectStoreExceptions.InvalidArgumentException("name 不能为空");
        }
        if (description == null || description.isBlank()) {
            throw new ObjectStoreExceptions.InvalidArgumentException("description 不能为空");
        }
        if (owner == null || owner.isBlank()) {
            throw new ObjectStoreExceptions.InvalidArgumentException("owner 不能为空");
        }
        byte[] csv = tableSource.loadCsv(tableId.trim()).orElseThrow(
                () -> new ObjectStoreExceptions.InvalidArgumentException(
                        "无法解析表格序号: " + tableId.trim()
                                + "。DataFrog 进程内没有对话表格内容源，不能编造 CSV"));
        if (csv.length == 0) {
            throw new ObjectStoreExceptions.InvalidArgumentException("表格内容为空: " + tableId.trim());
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
        return new DataObjectRegistryService.RegisterCommand(
                name.trim(),
                description.trim(),
                "user",
                owner,
                Visibility.PRIVATE.value(),
                List.of(GENERIC_TABLE_REF),
                "通用表格",
                frequency,
                "agent",
                "",
                List.of(),
                columns,
                null,
                null,
                "",
                "",
                coverageStart,
                coverageEnd,
                csv,
                List.of(),
                null,
                null);
    }

    static List<String> parseHeader(byte[] csv) {
        String text = new String(csv, StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        int nl = text.indexOf('\n');
        String headerLine = nl < 0 ? text : text.substring(0, nl);
        if (headerLine.endsWith("\r")) {
            headerLine = headerLine.substring(0, headerLine.length() - 1);
        }
        if (headerLine.isBlank()) {
            throw new ObjectStoreExceptions.InvalidArgumentException("CSV 缺少表头，无法登记列");
        }
        List<String> columns = new ArrayList<>();
        for (String part : headerLine.split(",", -1)) {
            String col = part.trim();
            if (col.length() >= 2 && col.startsWith("\"") && col.endsWith("\"")) {
                col = col.substring(1, col.length() - 1);
            }
            if (col.isBlank()) {
                throw new ObjectStoreExceptions.InvalidArgumentException("CSV 表头存在空列名");
            }
            columns.add(col);
        }
        return columns;
    }
}
