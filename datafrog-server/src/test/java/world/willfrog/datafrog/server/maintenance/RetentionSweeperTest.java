package world.willfrog.datafrog.server.maintenance;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import world.willfrog.datafrog.server.config.DatafrogRuntimeConfigLoader;
import world.willfrog.datafrog.server.objectdata.repo.CatalogRecordMapper;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectMapper;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectRow;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectVersionMapper;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectVersionRow;
import world.willfrog.datafrog.server.objectdata.service.ContentStorageService;
import world.willfrog.datafrog.server.semanticindex.QdrantClientProvider;
import world.willfrog.datafrog.server.semanticindex.SemanticIndexService;
import world.willfrog.datafrog.server.semanticindex.SemanticIndexSettings;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RetentionSweeperTest {

    private static final byte[] SAMPLE_PARQUET_BYTES =
            "PAR1-test-part".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path dataRoot;

    private ContentStorageService contentStore;
    private DataObjectMapper objectMapper;
    private DataObjectVersionMapper versionMapper;
    private CatalogRecordMapper catalogMapper;
    private SemanticIndexService semanticIndex;
    private RetentionCheckMapper checkMapper;
    private RetentionSweeper sweeper;

    @BeforeEach
    void setUp() {
        contentStore = new ContentStorageService(dataRoot.toString(), false);
        objectMapper = mock(DataObjectMapper.class);
        versionMapper = mock(DataObjectVersionMapper.class);
        catalogMapper = mock(CatalogRecordMapper.class);
        semanticIndex = mock(SemanticIndexService.class);
        checkMapper = mock(RetentionCheckMapper.class);
        RetentionCheckRecorder checkRecorder = new RetentionCheckRecorder(checkMapper);
        sweeper = new RetentionSweeper(
                objectMapper,
                versionMapper,
                catalogMapper,
                contentStore,
                semanticIndex,
                mock(QdrantClientProvider.class),
                mock(SemanticIndexSettings.class),
                checkRecorder,
                mock(DatafrogRuntimeConfigLoader.class));
    }

    @Test
    void sweepDoesNotDeleteAnyFilesWhenPolicyIsDisabled() throws IOException {
        assertFalse(RetentionSweeper.POLICY_ENABLED);

        writePart("ds_deleted/v1");
        writePart("ds_keep/v1");
        writePart("ds_keep/v2");

        DataObjectRow activeRow = activeObjectRow("ds_keep", 2, 1);
        when(objectMapper.listAllActive(200, 0)).thenReturn(List.of(activeRow));
        when(versionMapper.getActive("ds_keep"))
                .thenReturn(versionRow("ds_keep", 2, "ds_keep/v2", "ACTIVE"));

        sweeper.sweep();

        assertTrue(contentStore.hasContentFiles("ds_deleted/v1"));
        assertTrue(Files.exists(dataRoot.resolve("ds_deleted/v1/part-000001.parquet")));
        assertTrue(contentStore.hasContentFiles("ds_keep/v1"));
        assertTrue(Files.exists(dataRoot.resolve("ds_keep/v1/part-000001.parquet")));
        assertTrue(contentStore.hasContentFiles("ds_keep/v2"));
        assertTrue(Files.exists(dataRoot.resolve("ds_keep/v2/part-000001.parquet")));

        verify(objectMapper, never()).listDeleted(anyInt(), anyInt());
        verify(versionMapper, never()).listByObject(anyString());
        verify(versionMapper, never()).markContentPurged(anyString(), anyInt(), anyLong());
        verify(catalogMapper, never()).insert(anyString(), anyString(), anyString(), anyString(), anyLong());
        verify(semanticIndex, never()).deleteByObjectId(anyString());
        verify(checkMapper, never()).insert(
                anyString(), eq("PURGE"), anyString(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void sweepRecordsRetainOkWhenActiveObjectContentFilesExist() throws IOException {
        writePart("ds_present/v1");
        DataObjectRow row = activeObjectRow("ds_present", 1, null);
        when(objectMapper.listAllActive(200, 0)).thenReturn(List.of(row));
        when(versionMapper.getActive("ds_present"))
                .thenReturn(versionRow("ds_present", 1, "ds_present/v1", "ACTIVE"));

        sweeper.sweep();

        verify(checkMapper).insert(
                eq("ds_present"),
                eq("RETAIN"),
                eq("内容文件仍在"),
                eq("内容文件仍在"),
                eq("OK"),
                eq(""),
                anyLong());
    }

    @Test
    void sweepRecordsRetainViolationWhenActiveObjectContentFilesAreMissing() {
        DataObjectRow row = activeObjectRow("ds_missing", 1, null);
        when(objectMapper.listAllActive(200, 0)).thenReturn(List.of(row));
        when(versionMapper.getActive("ds_missing"))
                .thenReturn(versionRow("ds_missing", 1, "ds_missing/v1", "ACTIVE"));

        sweeper.sweep();

        verify(checkMapper).insert(
                eq("ds_missing"),
                eq("RETAIN"),
                eq("内容文件仍在"),
                eq("内容文件缺失"),
                eq("VIOLATION"),
                eq("版本目录没有内容 part: ds_missing/v1"),
                anyLong());
    }

    private void writePart(String contentPath) throws IOException {
        Path dir = dataRoot.resolve(contentPath);
        Files.createDirectories(dir);
        Files.write(dir.resolve("part-000001.parquet"), SAMPLE_PARQUET_BYTES);
    }

    private static DataObjectRow activeObjectRow(String objectId, int currentVersion, Integer versionKeepLast) {
        return new DataObjectRow(
                objectId, objectId, "retention sweeper test", "user", "owner-1", "private",
                "[]", "cn-equity", "daily", "fetch", "", "[]", "[\"symbol\",\"trade_date\"]", "[]",
                null, null, currentVersion, "csv", "none", "ACTIVE",
                1L, 1L, null, versionKeepLast, null);
    }

    private static DataObjectVersionRow versionRow(String objectId, int version, String contentPath, String status) {
        return new DataObjectVersionRow(
                objectId, version, "", null, "2026-06-01", contentPath, 1, "[]",
                1L, "2026-06-01", "checksum", null, null, status, 1L, 1L, null);
    }
}
