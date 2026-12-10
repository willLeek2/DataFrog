package world.willfrog.datafrog.server.objectdata.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContentStorageServiceTest {

    private static final String CONTENT_PATH = "obj-1/v1";

    @TempDir
    Path dataRoot;

    private ContentStorageService store;

    @BeforeEach
    void startStore() {
        store = new ContentStorageService(dataRoot.toString(), false);
        store.verifyDataRootVolume();
        byte[] csv = """
                symbol,name,close,trade_date
                S1,贵州茅台,1.5,2024-06-01
                S1,五粮液,2.0,2024-06-02
                S2,x,1.5,NaN
                S2,x,1.5,not-a-date
                S2,x,1.5,2024-01-01
                S3,y,9,NaN
                """.getBytes(StandardCharsets.UTF_8);
        ContentStorageService.PendingPart pending = store.writePendingPart(csv);
        store.commitPart(CONTENT_PATH, pending, 1);
    }

    @AfterEach
    void stopStore() {
        if (store != null) {
            store.closeRootConnection();
        }
    }

    @Test
    void openRootThenDuplicateAndCloseDerivedDoesNotThrow() throws Exception {
        try (Connection derived = store.openDerivedConnectionForTest()) {
            assertNotNull(derived);
            assertFalse(derived.isClosed());
        }
    }

    @Test
    void textEqualsHitsChineseName() {
        ContentStorageService.ConditionEval hit = store.evaluateCondition(
                CONTENT_PATH, "symbol", "S1", "name", "等于", "贵州茅台",
                "trade_date", null, null);
        assertEquals(1, countHits(hit));
        assertEquals("贵州茅台", hit.value());
        assertEquals("2024-06-01", hit.date());
    }

    @Test
    void numericEqualsStillHitsClose() {
        ContentStorageService.ConditionEval hit = store.evaluateCondition(
                CONTENT_PATH, "symbol", "S1", "close", "等于", "1.5",
                "trade_date", null, null);
        assertEquals(1, countHits(hit));
        assertEquals("1.5", hit.value());
        assertEquals("2024-06-01", hit.date());
    }

    @Test
    void unparseableDatesAreExcludedWithoutTimeRange() {
        ContentStorageService.ConditionEval mixed = store.evaluateCondition(
                CONTENT_PATH, "symbol", "S2", "close", "等于", "1.5",
                "trade_date", null, null);
        assertEquals(1, mixed.scopedRowCount());
        assertEquals("1.5", mixed.value());
        assertEquals("2024-01-01", mixed.date());

        ContentStorageService.ConditionEval onlyUnparseable = store.evaluateCondition(
                CONTENT_PATH, "symbol", "S3", "close", "等于", "9",
                "trade_date", null, null);
        assertEquals(0, onlyUnparseable.scopedRowCount());
        assertNull(onlyUnparseable.value());
        assertNull(onlyUnparseable.date());
    }

    @Test
    void inspectCsvDatesSupportsIsoCompactAndEpochMillisAndIgnoresNumericMetrics() {
        byte[] millisCsv = """
                ts_code,trade_date,amount,vol,close
                000300.SH,1780243200000,1780243200000,20260601,4844.2556
                000300.SH,1782230400000,1782230400000,20260624,4943.0197
                """.getBytes(StandardCharsets.UTF_8);
        ContentStorageService.CsvDateOverview millisOverview = store.inspectCsvDates(millisCsv);
        assertEquals(2L, millisOverview.rowCount());
        assertEquals(List.of("trade_date"), millisOverview.dateColumns());
        assertEquals("2026-06-01", millisOverview.minDate());
        assertEquals("2026-06-24", millisOverview.maxDate());

        byte[] compactCsv = """
                ts_code,end_date,total_mv,vol
                000001.SZ,20260331,1780243200000,20260331
                000001.SZ,20260630,1782230400000,20260630
                """.getBytes(StandardCharsets.UTF_8);
        ContentStorageService.CsvDateOverview compactOverview = store.inspectCsvDates(compactCsv);
        assertEquals(List.of("end_date"), compactOverview.dateColumns());
        assertEquals("2026-03-31", compactOverview.minDate());
        assertEquals("2026-06-30", compactOverview.maxDate());

        byte[] arbitraryIsoColCsv = """
                ts_code,report_period,amount,vol
                000001.SZ,2026-01-15,1780243200000,20260115
                000001.SZ,2026-02-20,1782230400000,20260220
                """.getBytes(StandardCharsets.UTF_8);
        ContentStorageService.CsvDateOverview isoOverview = store.inspectCsvDates(arbitraryIsoColCsv);
        assertEquals(List.of("report_period"), isoOverview.dateColumns());
        assertEquals("2026-01-15", isoOverview.minDate());
        assertEquals("2026-02-20", isoOverview.maxDate());
    }

    @Test
    void inspectCsvDatesRejectsInvalidCalendarOutOfRangeMillisAndNumericOnlyTables() {
        byte[] numericOnlyCsv = """
                ts_code,amount,total_mv,vol,decimal_13
                000300.SH,1780243200000,1782230400000,20260601,1234567890.12
                """.getBytes(StandardCharsets.UTF_8);
        ContentStorageService.CsvDateOverview numericOverview = store.inspectCsvDates(numericOnlyCsv);
        assertEquals(List.of(), numericOverview.dateColumns());
        assertNull(numericOverview.minDate());
        assertNull(numericOverview.maxDate());

        byte[] invalidDatesCsv = """
                trade_date,end_date,cal_date,nav_date
                2026-02-30,20260230,9999999999999,1234567890.12
                """.getBytes(StandardCharsets.UTF_8);
        ContentStorageService.CsvDateOverview invalidOverview = store.inspectCsvDates(invalidDatesCsv);
        assertEquals(List.of(), invalidOverview.dateColumns());
        assertNull(invalidOverview.minDate());
        assertNull(invalidOverview.maxDate());
    }

    @Test
    void conditionFilterDoesNotTreat13CharDecimalAsEpochMillis() {
        byte[] csv = """
                symbol,close,trade_date
                S1,10.0,1234567890.12
                S1,12.0,1780243200000
                """.getBytes(StandardCharsets.UTF_8);
        ContentStorageService.PendingPart pending = store.writePendingPart(csv);
        store.commitPart("obj-decimal-date/v1", pending, 1);

        ContentStorageService.ConditionEval eval = store.evaluateCondition(
                "obj-decimal-date/v1", "symbol", "S1", "close", "大于", "9",
                "trade_date", null, null);
        assertEquals(1, eval.scopedRowCount());
        assertEquals("12.0", eval.value());
        assertEquals("2026-06-01", eval.date());
    }

    @Test
    void maxDateInFileAndExportHandleMillisCompactAndSkipExistingCompanionColumn() throws Exception {
        byte[] millisCsv = """
                ts_code,trade_date,amount
                000300.SH,1780243200000,1780243200000
                000300.SH,1782230400000,1782230400000
                """.getBytes(StandardCharsets.UTF_8);
        ContentStorageService.PendingPart p1 = store.writePendingPart(millisCsv);
        store.commitPart("obj-millis/v1", p1, 1);
        assertEquals("2026-06-24", store.maxDateInPart("obj-millis/v1", "part-000001.parquet"));

        ContentStorageService.ExportResult export = store.exportCsv("obj-millis", 1, "obj-millis/v1", "csv", "none");
        Path exportedFile = Path.of(export.exportDir()).resolve(export.shards().get(0).fileName());
        List<String> lines = Files.readAllLines(exportedFile, StandardCharsets.UTF_8);
        assertEquals("ts_code,trade_date,trade_date_yyyymmdd,amount", lines.get(0));
        assertEquals("000300.SH,1780243200000,20260601,1780243200000", lines.get(1));
        assertEquals("000300.SH,1782230400000,20260624,1782230400000", lines.get(2));

        byte[] existingCompanionCsv = """
                ts_code,end_date,end_date_yyyymmdd,vol
                000001.SZ,20260331,20260331,20260331
                000001.SZ,20260630,20260630,20260630
                """.getBytes(StandardCharsets.UTF_8);
        ContentStorageService.PendingPart p2 = store.writePendingPart(existingCompanionCsv);
        store.commitPart("obj-compact/v1", p2, 1);
        assertEquals("2026-06-30", store.maxDateInPart("obj-compact/v1", "part-000001.parquet"));

        ContentStorageService.ExportResult export2 = store.exportCsv("obj-compact", 1, "obj-compact/v1", "csv", "none");
        Path exportedFile2 = Path.of(export2.exportDir()).resolve(export2.shards().get(0).fileName());
        List<String> lines2 = Files.readAllLines(exportedFile2, StandardCharsets.UTF_8);
        assertEquals("ts_code,end_date,end_date_yyyymmdd,vol", lines2.get(0));
        assertTrue(lines2.get(1).startsWith("000001.SZ,20260331,20260331,20260331"));
    }

    private static long countHits(ContentStorageService.ConditionEval hit) {
        return hit.value() == null ? 0 : 1;
    }
}
