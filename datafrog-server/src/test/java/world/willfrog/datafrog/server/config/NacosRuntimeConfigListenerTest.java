package world.willfrog.datafrog.server.config;

import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;
import world.willfrog.datafrog.server.semanticindex.SemanticIndexSettings;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NacosRuntimeConfigListenerTest {

    private ObjectMapper objectMapper;
    private MockEnvironment environment;
    private DatafrogRuntimeConfigLoader loader;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        environment = new MockEnvironment();
        SemanticIndexSettings settings = new SemanticIndexSettings(
                "shared-qdrant", 6334, "datafrog_objects",
                "https://api.openai.com/v1", "", "text-embedding-3-small", 1024);
        loader = new DatafrogRuntimeConfigLoader(objectMapper, settings);
    }

    @Test
    void resolveSubscriptions_shouldAcceptDataIdWithoutTargetFile() {
        environment.setProperty("datafrog.config.nacos.subscriptions[0].data-id", "datafrog-runtime.json");
        environment.setProperty("datafrog.config.nacos.subscriptions[0].group", "datafrog-config");
        environment.setProperty("datafrog.config.nacos.subscriptions[1].data-id", "");

        NacosRuntimeConfigListener bridge = new NacosRuntimeConfigListener(objectMapper, environment, loader);
        injectValueField(bridge, "group", "datafrog-config");

        List<NacosRuntimeConfigListener.Subscription> subscriptions = bridge.resolveSubscriptions();

        assertEquals(1, subscriptions.size());
        assertEquals("datafrog-runtime.json", subscriptions.get(0).getDataId());
        assertEquals("datafrog-config", subscriptions.get(0).getGroup());
    }

    @Test
    void listener_shouldRefreshProcessSnapshotWithoutWritingDisk(@TempDir Path tempDir) throws Exception {
        environment.setProperty("datafrog.config.nacos.subscriptions[0].data-id", "datafrog-runtime.json");
        environment.setProperty("datafrog.config.nacos.subscriptions[0].group", "datafrog-config");

        NacosRuntimeConfigListener bridge = new NacosRuntimeConfigListener(objectMapper, environment, loader);
        injectValueField(bridge, "enabled", true);
        injectValueField(bridge, "group", "datafrog-config");
        injectValueField(bridge, "serverAddr", "127.0.0.1:8848");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(anyString(), anyString(), anyLong()))
                .thenReturn("{\"exportDailyLimitPerUser\":3}",
                        "{\"exportDailyLimitPerUser\":8,\"maintenanceAdminUserIds\":\"ops\"}");
        injectValueField(bridge, "configService", mockConfigService);

        bridge.init();

        assertEquals(3, loader.current().orElseThrow().getExportDailyLimitPerUser());
        verify(mockConfigService).getConfig("datafrog-runtime.json", "datafrog-config", 5000L);

        ArgumentCaptor<Listener> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
        verify(mockConfigService).addListener(eq("datafrog-runtime.json"), eq("datafrog-config"),
                listenerCaptor.capture());

        listenerCaptor.getValue().receiveConfigInfo("{\"exportDailyLimitPerUser\":8}");

        DatafrogRuntimeConfig cfg = loader.current().orElseThrow();
        assertEquals(8, cfg.getExportDailyLimitPerUser());
        assertEquals("ops", cfg.getMaintenanceAdminUserIds());
        assertTrue(Files.list(tempDir).findAny().isEmpty());
    }

    @Test
    void listener_shouldKeepSnapshotWhenChainGoesBlank() throws Exception {
        environment.setProperty("datafrog.config.nacos.subscriptions[0].data-id", "datafrog-runtime.json");

        NacosRuntimeConfigListener bridge = new NacosRuntimeConfigListener(objectMapper, environment, loader);
        injectValueField(bridge, "enabled", true);
        injectValueField(bridge, "group", "datafrog-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("datafrog-runtime.json"), eq("datafrog-config"), anyLong()))
                .thenReturn("{\"exportReexportCooldownSeconds\":12}", "   ");
        injectValueField(bridge, "configService", mockConfigService);

        bridge.init();
        assertEquals(12, loader.current().orElseThrow().getExportReexportCooldownSeconds());

        ArgumentCaptor<Listener> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
        verify(mockConfigService).addListener(eq("datafrog-runtime.json"), eq("datafrog-config"),
                listenerCaptor.capture());
        listenerCaptor.getValue().receiveConfigInfo("   ");

        assertEquals(12, loader.current().orElseThrow().getExportReexportCooldownSeconds());
    }

    @Test
    void apply_shouldKeepSnapshotWhenPushedJsonIsInvalid() throws Exception {
        environment.setProperty("datafrog.config.nacos.subscriptions[0].data-id", "datafrog-runtime.json");

        NacosRuntimeConfigListener bridge = new NacosRuntimeConfigListener(objectMapper, environment, loader);
        injectValueField(bridge, "enabled", true);
        injectValueField(bridge, "group", "datafrog-config");

        ConfigService mockConfigService = mock(ConfigService.class);
        when(mockConfigService.getConfig(eq("datafrog-runtime.json"), eq("datafrog-config"), anyLong()))
                .thenReturn("{\"maintenanceSweepIntervalMs\":1000}", "{broken");
        injectValueField(bridge, "configService", mockConfigService);

        bridge.init();
        ArgumentCaptor<Listener> listenerCaptor = ArgumentCaptor.forClass(Listener.class);
        verify(mockConfigService).addListener(eq("datafrog-runtime.json"), eq("datafrog-config"),
                listenerCaptor.capture());
        listenerCaptor.getValue().receiveConfigInfo("{broken");

        assertEquals(1000L, loader.current().orElseThrow().getMaintenanceSweepIntervalMs());
    }

    private static void injectValueField(Object target, String fieldName, Object value) {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                java.lang.reflect.Field field = type.getDeclaredField(fieldName);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalStateException("missing field " + fieldName);
    }
}
