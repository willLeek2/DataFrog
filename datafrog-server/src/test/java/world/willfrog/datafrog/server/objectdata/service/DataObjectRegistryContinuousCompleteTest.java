package world.willfrog.datafrog.server.objectdata.service;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import world.willfrog.datafrog.server.maintenance.SemanticIndexFailureCounter;
import world.willfrog.datafrog.server.objectdata.repo.BackfillDayMapper;
import world.willfrog.datafrog.server.objectdata.repo.CatalogRecordMapper;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectMapper;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectRow;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectVersionMapper;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectVersionRow;
import world.willfrog.datafrog.server.semanticindex.SemanticIndexService;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataObjectRegistryContinuousCompleteTest {

    private static final String OBJECT_ID = "ds_fresh01";

    @Test
    void blankGenTaskWritesEmptyDateAndFalseGapWithoutQueryingDays() {
        recomputeWithoutQueryingDays("");
    }

    @Test
    void nullGenTaskWritesEmptyDateAndFalseGapWithoutQueryingDays() {
        recomputeWithoutQueryingDays(null);
    }

    @Test
    void allDaysArrivedWritesLastDateAndFalseGap() {
        recomputeWithDays(
                List.of(day("2024-01-01", "SUCCEEDED"), day("2024-01-02", "SUCCEEDED"),
                        day("2024-01-03", "SUCCEEDED")),
                "2024-01-03", false);
    }

    @Test
    void middleGapWritesLastConsecutiveDateAndTrueGap() {
        recomputeWithDays(
                List.of(day("2024-01-01", "SUCCEEDED"), day("2024-01-02", "PENDING"),
                        day("2024-01-03", "SUCCEEDED")),
                "2024-01-01", true);
    }

    @Test
    void firstDayMissingWritesEmptyDateAndFalseGap() {
        recomputeWithDays(
                List.of(day("2024-01-01", "PENDING"), day("2024-01-02", "SUCCEEDED"),
                        day("2024-01-03", "SUCCEEDED")),
                "", false);
    }

    private static void recomputeWithoutQueryingDays(String genTask) {
        DataObjectMapper objectMapper = mock(DataObjectMapper.class);
        DataObjectVersionMapper versionMapper = mock(DataObjectVersionMapper.class);
        when(objectMapper.getById(OBJECT_ID)).thenReturn(objectRow(genTask));
        when(versionMapper.getActive(OBJECT_ID)).thenReturn(activeVersion());
        when(versionMapper.updateContinuousComplete(OBJECT_ID, 1, "", false)).thenReturn(1);

        DataObjectRegistryService registry = new DataObjectRegistryService(
                objectMapper,
                versionMapper,
                mock(CatalogRecordMapper.class),
                throwingDayMapper(),
                mock(SemanticDefinitionService.class),
                mock(ContentStorageService.class),
                mock(ConventionValidator.class),
                mock(SemanticIndexService.class),
                new SemanticIndexFailureCounter(),
                mock(PlatformTransactionManager.class));
        registry.recomputeContinuousComplete(OBJECT_ID);

        verify(versionMapper).updateContinuousComplete(OBJECT_ID, 1, "", false);
    }

    private static void recomputeWithDays(List<BackfillDayMapper.DayRow> days, String expectedDate, boolean expectedGap) {
        DataObjectMapper objectMapper = mock(DataObjectMapper.class);
        DataObjectVersionMapper versionMapper = mock(DataObjectVersionMapper.class);
        BackfillDayMapper dayMapper = mock(BackfillDayMapper.class);
        when(objectMapper.getById(OBJECT_ID)).thenReturn(objectRow("task-1"));
        when(versionMapper.getActive(OBJECT_ID)).thenReturn(activeVersion());
        when(dayMapper.tableExists()).thenReturn(true);
        when(dayMapper.listInCoverage("task-1", "2024-01-01", "2024-01-10")).thenReturn(days);
        when(versionMapper.updateContinuousComplete(OBJECT_ID, 1, expectedDate, expectedGap)).thenReturn(1);

        DataObjectRegistryService registry = new DataObjectRegistryService(
                objectMapper,
                versionMapper,
                mock(CatalogRecordMapper.class),
                dayMapper,
                mock(SemanticDefinitionService.class),
                mock(ContentStorageService.class),
                mock(ConventionValidator.class),
                mock(SemanticIndexService.class),
                new SemanticIndexFailureCounter(),
                mock(PlatformTransactionManager.class));
        registry.recomputeContinuousComplete(OBJECT_ID);

        verify(versionMapper).updateContinuousComplete(OBJECT_ID, 1, expectedDate, expectedGap);
    }

    private static BackfillDayMapper.DayRow day(String tradeDate, String status) {
        return new BackfillDayMapper.DayRow(tradeDate, status);
    }

    private static BackfillDayMapper throwingDayMapper() {
        return new BackfillDayMapper() {
            @Override
            public boolean tableExists() {
                throw new AssertionError("blank gen_task must not query backfill days");
            }

            @Override
            public List<DayRow> listInCoverage(String generationTaskId, String coverageStart, String coverageEnd) {
                throw new AssertionError("blank gen_task must not query backfill days");
            }
        };
    }

    private static DataObjectRow objectRow(String genTask) {
        return new DataObjectRow(
                OBJECT_ID, "fresh-object", "blank gen task fixture", "user", "owner-1", "private",
                "[]", "cn-equity", "daily", "fetch", genTask, "[]", "[\"trade_date\"]", "[]",
                null, null, 1, "csv", "none", "ACTIVE", 1L, 1L, null, null, null);
    }

    private static DataObjectVersionRow activeVersion() {
        return new DataObjectVersionRow(
                OBJECT_ID, 1, "", null, "2024-01-01", OBJECT_ID + "/v1", 1, "[]",
                1L, "2024-01-10", "checksum", null, null, "ACTIVE", 1L, 1L, null);
    }
}
