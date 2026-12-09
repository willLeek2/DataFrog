package world.willfrog.datafrog.server.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.datafrog.server.semanticindex.SemanticIndexSettings;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatafrogRuntimeConfigLoaderTest {

    private SemanticIndexSettings semanticIndexSettings;
    private DatafrogRuntimeConfigLoader loader;

    @BeforeEach
    void setUp() {
        semanticIndexSettings = new SemanticIndexSettings(
                "shared-qdrant", 6334, "datafrog_objects",
                "https://api.openai.com/v1", "", "text-embedding-3-small", 1024);
        loader = new DatafrogRuntimeConfigLoader(new ObjectMapper(), semanticIndexSettings);
    }

    @Test
    void applyRawJson_shouldRefreshSnapshotForHotConfigConsumers() {
        String json = "{"
                + "\"exportDailyLimitPerUser\":11,"
                + "\"exportReexportCooldownSeconds\":7,"
                + "\"maintenanceAdminUserIds\":\"admin-1,admin-2\","
                + "\"maintenanceSweepIntervalMs\":60000,"
                + "\"authPassthroughUserId\":\"user-a\""
                + "}";

        loader.applyRawJson(json.getBytes(StandardCharsets.UTF_8));

        DatafrogRuntimeConfig cfg = loader.current().orElseThrow();
        assertEquals(11, cfg.getExportDailyLimitPerUser());
        assertEquals(7, cfg.getExportReexportCooldownSeconds());
        assertEquals("admin-1,admin-2", cfg.getMaintenanceAdminUserIds());
        assertEquals(60000L, cfg.getMaintenanceSweepIntervalMs());
        assertEquals("user-a", loader.getHotAuthPassthroughUserId());
    }

    @Test
    void applyRawJson_shouldOverrideSemanticIndexSettings() {
        String json = "{"
                + "\"qdrantHost\":\"qdrant.internal\","
                + "\"qdrantPort\":7334,"
                + "\"qdrantCollection\":\"lane_objects\""
                + "}";

        loader.applyRawJson(json.getBytes(StandardCharsets.UTF_8));

        assertEquals("qdrant.internal", semanticIndexSettings.getQdrantHost());
        assertEquals(7334, semanticIndexSettings.getQdrantPort());
        assertEquals("lane_objects", semanticIndexSettings.getCollection());
        assertEquals(1, semanticIndexSettings.getQdrantConfigVersion());
    }

    @Test
    void applyRawJson_shouldIgnoreUnknownFieldsIncludingAgentLaneTag() {
        String json = "{\"authPassthroughUserId\":\"user-b\",\"agentLaneTag\":\"should-not-bind\"}";

        loader.applyRawJson(json.getBytes(StandardCharsets.UTF_8));

        assertEquals("user-b", loader.getHotAuthPassthroughUserId());
        assertTrue(loader.current().isPresent());
    }

    @Test
    void applyRawJson_shouldKeepPreviousSnapshotWhenJsonInvalid() {
        loader.applyRawJson("{\"exportDailyLimitPerUser\":9}".getBytes(StandardCharsets.UTF_8));

        loader.applyRawJson("{broken".getBytes(StandardCharsets.UTF_8));

        assertEquals(9, loader.current().orElseThrow().getExportDailyLimitPerUser());
    }

    @Test
    void current_shouldBeEmptyBeforeFirstSuccessfulApply() {
        assertTrue(loader.current().isEmpty());
        assertNull(loader.getHotAuthPassthroughUserId());
    }

    @Test
    void applyRawJson_shouldResolveEnvPlaceholders() {
        String path = System.getenv("PATH");
        if (path == null || path.isEmpty()) {
            return;
        }
        loader.applyRawJson("{\"qdrantHost\":\"${PATH}\"}".getBytes(StandardCharsets.UTF_8));
        assertEquals(path, loader.current().orElseThrow().getQdrantHost());
    }
}
