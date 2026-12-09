package world.willfrog.datafrog.server.objectdata.service;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ArchiveFillServiceTest {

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
    void fillsGenericTableAllColumnsAndDailyRange() {
        ContentStorageService store = mock(ContentStorageService.class);
        byte[] csv = "trade_date,ts_code,close\n2024-01-01,000001.SZ,10\n2024-01-02,000001.SZ,11\n"
                .getBytes(StandardCharsets.UTF_8);
        when(store.inspectCsvDates(any())).thenReturn(
                new ContentStorageService.CsvDateOverview(2, List.of("trade_date"), "2024-01-01", "2024-01-02"));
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
    void noDateColumnUsesShanghaiTodayAndSinglePeriod() {
        ZoneId shanghai = ZoneId.of("Asia/Shanghai");
        Clock clock = Clock.fixed(LocalDate.of(2026, 12, 10).atStartOfDay(shanghai).toInstant(), shanghai);
        ContentStorageService store = mock(ContentStorageService.class);
        byte[] csv = "name,value\na,1\n".getBytes(StandardCharsets.UTF_8);
        when(store.inspectCsvDates(any())).thenReturn(
                new ContentStorageService.CsvDateOverview(1, List.of(), null, null));
        ArchiveFillService fill = new ArchiveFillService(store, clock);
        ArchiveFillService.CsvDefaults defaults = fill.defaultsFromCsv(csv);
        assertEquals("2026-12-10", defaults.coverageStart());
        assertEquals("2026-12-10", defaults.coverageEnd());
        assertEquals("single_period", defaults.frequency());
        assertEquals(List.of("name", "value"), defaults.primaryKey());
    }
}
