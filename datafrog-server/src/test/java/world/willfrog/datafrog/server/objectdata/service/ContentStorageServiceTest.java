package world.willfrog.datafrog.server.objectdata.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.BitSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContentStorageServiceTest {

    private static final String CONTENT_PATH = "obj-1/v1";
    private static final String SHARD_HEADER = "symbol,seq,val";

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

    @Test
    void invalidCompactDateAfterRow100DoesNotThrowAcrossInspectMaxAndExport() throws Exception {
        StringBuilder sb = new StringBuilder("ts_code,end_date,revenue\n");
        for (int i = 0; i < 100; i++) {
            sb.append("000001.SZ,").append(i % 2 == 0 ? "20260331" : "20260630").append(",").append(1000 + i).append("\n");
        }
        sb.append("000001.SZ,20230230,9999\n");
        byte[] csv = sb.toString().getBytes(StandardCharsets.UTF_8);

        ContentStorageService.CsvDateOverview overview = store.inspectCsvDates(csv);
        assertEquals(101L, overview.rowCount());
        assertEquals(List.of("end_date"), overview.dateColumns());
        assertEquals("2026-03-31", overview.minDate());
        assertEquals("2026-06-30", overview.maxDate());

        ContentStorageService.PendingPart pending = store.writePendingPart(csv);
        store.commitPart("obj-row101-invalid/v1", pending, 1);
        assertEquals("2026-06-30", store.maxDateInPart("obj-row101-invalid/v1", "part-000001.parquet"));

        ContentStorageService.ExportResult export =
                store.exportCsv("obj-row101-invalid", 1, "obj-row101-invalid/v1", "csv", "none");
        Path exportedFile = Path.of(export.exportDir()).resolve(export.shards().get(0).fileName());
        List<String> lines = Files.readAllLines(exportedFile, StandardCharsets.UTF_8);
        assertEquals(102, lines.size());
        assertEquals("ts_code,end_date,end_date_yyyymmdd,revenue", lines.get(0));
        assertEquals("000001.SZ,20260331,20260331,1000", lines.get(1));
        assertEquals("000001.SZ,20230230,,9999", lines.get(101));
    }

    @Test
    void mixedDateFormatsInSameTradeDateColumnWorkAcrossInspectMaxAndExport() throws Exception {
        byte[] csv = """
                ts_code,trade_date,close
                000300.SH,2026-05-29,4800.0
                000300.SH,20260601,4844.2556
                000300.SH,1782230400000,4943.0197
                """.getBytes(StandardCharsets.UTF_8);

        ContentStorageService.CsvDateOverview overview = store.inspectCsvDates(csv);
        assertEquals(3L, overview.rowCount());
        assertEquals(List.of("trade_date"), overview.dateColumns());
        assertEquals("2026-05-29", overview.minDate());
        assertEquals("2026-06-24", overview.maxDate());

        ContentStorageService.PendingPart pending = store.writePendingPart(csv);
        store.commitPart("obj-mixed-date/v1", pending, 1);
        assertEquals("2026-06-24", store.maxDateInPart("obj-mixed-date/v1", "part-000001.parquet"));

        ContentStorageService.ExportResult export =
                store.exportCsv("obj-mixed-date", 1, "obj-mixed-date/v1", "csv", "none");
        Path exportedFile = Path.of(export.exportDir()).resolve(export.shards().get(0).fileName());
        List<String> lines = Files.readAllLines(exportedFile, StandardCharsets.UTF_8);
        assertEquals("ts_code,trade_date,trade_date_yyyymmdd,close", lines.get(0));
        assertEquals("000300.SH,2026-05-29,20260529,4800.0", lines.get(1));
        assertEquals("000300.SH,20260601,20260601,4844.2556", lines.get(2));
        assertEquals("000300.SH,1782230400000,20260624,4943.0197", lines.get(3));
    }

    @Test
    void exactlyOneMillionRowsGiveOneSlice() throws Exception {
        assertExportSlices("obj-exact", 1_000_000, new long[]{1_000_000});
    }

    @Test
    void oneRowBeyondOneMillionGivesTwoSlices() throws Exception {
        assertExportSlices("obj-plus-one", 1_000_001, new long[]{1_000_000, 1});
    }

    private void assertExportSlices(String objectId, int dataRows, long[] expectedRowsPerSlice)
            throws Exception {
        byte[] csv = buildShardCsv(dataRows);
        ContentStorageService.PendingPart pending = store.writePendingPart(csv);
        store.commitPart(objectId + "/v1", pending, 1);

        ContentStorageService.ExportResult export =
                store.exportCsv(objectId, 1, objectId + "/v1", "csv", "none");

        assertEquals(expectedRowsPerSlice.length, export.shards().size(), "slice count");
        BitSet seen = new BitSet(dataRows + 1);
        for (int i = 0; i < expectedRowsPerSlice.length; i++) {
            Path slice = Path.of(export.exportDir()).resolve(export.shards().get(i).fileName());
            assertEquals(expectedRowsPerSlice[i], countShardDataRows(slice, seen), "data rows in slice " + (i + 1));
        }
        assertEquals(dataRows, seen.cardinality(), "rows lost or duplicated across slices");
        assertEquals(dataRows + 1, seen.nextClearBit(1), "sequence numbers must cover 1.." + dataRows);
    }

    private static byte[] buildShardCsv(int dataRows) {
        StringBuilder sb = new StringBuilder(dataRows * 24 + 32).append(SHARD_HEADER).append('\n');
        for (int i = 1; i <= dataRows; i++) {
            sb.append('S').append(i % 50).append(',').append(i).append(',').append(i * 3L + 7).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 逐行读取分片：核对表头与数值列，把序号记入位图，返回数据行数。 */
    private static long countShardDataRows(Path slice, BitSet seen) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(slice, StandardCharsets.UTF_8)) {
            assertEquals(SHARD_HEADER, reader.readLine(), "slice header");
            long rows = 0;
            String line;
            while ((line = reader.readLine()) != null) {
                int firstComma = line.indexOf(',');
                int secondComma = line.indexOf(',', firstComma + 1);
                int seq = Integer.parseInt(line.substring(firstComma + 1, secondComma));
                assertEquals(seq * 3L + 7, Long.parseLong(line.substring(secondComma + 1)), "value of row " + seq);
                assertFalse(seen.get(seq), "duplicate row " + seq);
                seen.set(seq);
                rows++;
            }
            return rows;
        }
    }

    private static long countHits(ContentStorageService.ConditionEval hit) {
        return hit.value() == null ? 0 : 1;
    }
}
