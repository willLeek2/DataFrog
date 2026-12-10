package world.willfrog.datafrog.server.objectdata.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ArchiveFillServiceTest {

    @TempDir
    Path dataRoot;

    private ContentStorageService store;

    @BeforeEach
    void setUp() {
        store = new ContentStorageService(dataRoot.toString(), false);
        store.verifyDataRootVolume();
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.closeRootConnection();
        }
    }

    @Test
    void quotedCommaColumnStaysOneHeader() {
        byte[] csv = "\"Last, First\",age\n\"Smith, John\",1\n".getBytes(StandardCharsets.UTF_8);
        assertEquals(List.of("Last, First", "age"), ArchiveFillService.parseHeader(csv));
    }

    @Test
    void bomPrefixIsStrippedBeforeHeader() {
        byte[] csv = ("\uFEFF" + "name,value\na,1\n").getBytes(StandardCharsets.UTF_8);
        assertEquals(List.of("name", "value"), ArchiveFillService.parseHeader(csv));
    }

    @Test
    void fillsGenericTableAllColumnsAndDailyRangeForIsoDate() {
        byte[] csv = "trade_date,ts_code,close\n2024-01-01,000001.SZ,10\n2024-01-02,000001.SZ,11\n"
                .getBytes(StandardCharsets.UTF_8);
        ArchiveFillService fill = new ArchiveFillService(store);
        ArchiveFillService.CsvDefaults defaults = fill.defaultsFromCsv(csv);
        assertEquals("generic_table", defaults.semanticRefs().get(0).name());
        assertEquals(1, defaults.semanticRefs().get(0).version());
        assertEquals(List.of("trade_date", "ts_code", "close"), defaults.primaryKey());
        assertEquals("通用表格", defaults.coverageScope());
        assertEquals("2024-01-01", defaults.coverageStart());
        assertEquals("2024-01-02", defaults.coverageEnd());
        assertEquals("daily", defaults.frequency());
    }

    @Test
    void fillsDailyRangeForEpochMillisTradeDateAndIgnoresNumericMetrics() {
        byte[] csv = """
                ts_code,trade_date,close,amount,vol
                000300.SH,1780243200000,4844.2556,1780243200000,20260601
                000300.SH,1782230400000,4943.0197,1782230400000,20260624
                """.getBytes(StandardCharsets.UTF_8);
        ArchiveFillService fill = new ArchiveFillService(store);
        ArchiveFillService.CsvDefaults defaults = fill.defaultsFromCsv(csv);
        assertEquals("2026-06-01", defaults.coverageStart());
        assertEquals("2026-06-24", defaults.coverageEnd());
        assertEquals("daily", defaults.frequency());
        assertEquals(List.of("ts_code", "trade_date", "close", "amount", "vol"), defaults.primaryKey());
    }

    @Test
    void fillsDailyRangeForCompactEndDate() {
        byte[] csv = """
                ts_code,end_date,revenue
                000001.SZ,20260331,1000
                000001.SZ,20260630,1200
                """.getBytes(StandardCharsets.UTF_8);
        ArchiveFillService fill = new ArchiveFillService(store);
        ArchiveFillService.CsvDefaults defaults = fill.defaultsFromCsv(csv);
        assertEquals("2026-03-31", defaults.coverageStart());
        assertEquals("2026-06-30", defaults.coverageEnd());
        assertEquals("daily", defaults.frequency());
    }

    @Test
    void noDateColumnUsesShanghaiTodayAndSinglePeriodEvenWithNumericLookalikes() {
        ZoneId shanghai = ZoneId.of("Asia/Shanghai");
        Clock clock = Clock.fixed(LocalDate.of(2026, 12, 10).atStartOfDay(shanghai).toInstant(), shanghai);
        byte[] csv = "name,amount,vol\na,1780243200000,20260601\n".getBytes(StandardCharsets.UTF_8);
        ArchiveFillService fill = new ArchiveFillService(store, clock);
        ArchiveFillService.CsvDefaults defaults = fill.defaultsFromCsv(csv);
        assertEquals("2026-12-10", defaults.coverageStart());
        assertEquals("2026-12-10", defaults.coverageEnd());
        assertEquals("single_period", defaults.frequency());
        assertEquals(List.of("name", "amount", "vol"), defaults.primaryKey());
    }
}
