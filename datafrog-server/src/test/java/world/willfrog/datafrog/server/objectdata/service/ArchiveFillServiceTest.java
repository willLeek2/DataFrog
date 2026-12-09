package world.willfrog.datafrog.server.objectdata.service;

import org.junit.jupiter.api.Test;
import world.willfrog.datafrog.server.objectdata.domain.Visibility;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ArchiveFillServiceTest {

    @Test
    void unresolvedTableIdIsInvalidArgument() {
        ContentStorageService store = mock(ContentStorageService.class);
        ArchiveFillService fill = new ArchiveFillService(store, tableId -> Optional.empty());
        ObjectStoreExceptions.InvalidArgumentException ex = assertThrows(
                ObjectStoreExceptions.InvalidArgumentException.class,
                () -> fill.fill("7", "12", "表", "说明"));
        assertTrueContains(ex.getMessage(), "无法解析表格序号");
    }

    @Test
    void fillsGenericTablePrivateOwnerAndAllColumnsAsPrimaryKey() {
        ContentStorageService store = mock(ContentStorageService.class);
        byte[] csv = "trade_date,ts_code,close\n2024-01-01,000001.SZ,10\n2024-01-02,000001.SZ,11\n"
                .getBytes(StandardCharsets.UTF_8);
        when(store.inspectCsvDates(any())).thenReturn(
                new ContentStorageService.CsvDateOverview(2, List.of("trade_date"), "2024-01-01", "2024-01-02"));
        ArchiveFillService fill = new ArchiveFillService(store, tableId -> Optional.of(csv));
        DataObjectRegistryService.RegisterCommand cmd = fill.fill("7", "3", "日线", "归档");
        assertEquals("7", cmd.owner());
        assertEquals(Visibility.PRIVATE.value(), cmd.visibility());
        assertEquals("user", cmd.sourceType());
        assertEquals("generic_table", cmd.semanticRefs().get(0).name());
        assertEquals(1, cmd.semanticRefs().get(0).version());
        assertEquals(List.of("trade_date", "ts_code", "close"), cmd.primaryKey());
        assertEquals("2024-01-01", cmd.coverageStart());
        assertEquals("2024-01-02", cmd.coverageEnd());
        assertEquals("daily", cmd.frequency());
        assertEquals("通用表格", cmd.coverageScope());
    }

    @Test
    void noDateColumnUsesShanghaiTodayForCoverage() {
        ZoneId shanghai = ZoneId.of("Asia/Shanghai");
        Clock clock = Clock.fixed(LocalDate.of(2026, 12, 10).atStartOfDay(shanghai).toInstant(), shanghai);
        ContentStorageService store = mock(ContentStorageService.class);
        byte[] csv = "name,value\na,1\n".getBytes(StandardCharsets.UTF_8);
        when(store.inspectCsvDates(any())).thenReturn(
                new ContentStorageService.CsvDateOverview(1, List.of(), null, null));
        ArchiveFillService fill = new ArchiveFillService(store, tableId -> Optional.of(csv), clock);
        DataObjectRegistryService.RegisterCommand cmd = fill.fill("7", "1", "名", "说明");
        assertEquals("2026-12-10", cmd.coverageStart());
        assertEquals("2026-12-10", cmd.coverageEnd());
        assertEquals("single_period", cmd.frequency());
        assertEquals(List.of("name", "value"), cmd.primaryKey());
    }

    private static void assertTrueContains(String actual, String expected) {
        if (actual == null || !actual.contains(expected)) {
            throw new AssertionError("expected message to contain `" + expected + "` but was: " + actual);
        }
    }
}
