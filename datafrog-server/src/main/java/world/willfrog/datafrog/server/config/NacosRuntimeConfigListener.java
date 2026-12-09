package world.willfrog.datafrog.server.config;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.alibaba.nacos.api.exception.NacosException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.Executor;

/**
 * Nacos 热配置内存监听器。把推送的 JSON 写入进程快照，不写本地配置文件。
 *
 * <p>订阅 Nacos Config 的指定 dataId，把生效 JSON 交给
 * {@link DatafrogRuntimeConfigLoader} 刷新进程内快照。快照是消费方的生效来源。</p>
 *
 * <p>dataId 解析按「泳道 → 主」候选链（见 {@link #candidateDataIds(Subscription)}）：
 * 容器设置了 AF_LANE_TRAFFIC_SCOPE_ID 时先查 "{scopeId}.{dataId}"（泳道覆盖），
 * 无内容再回落 "{dataId}"（主配置）；整链为空打 error 日志，加载器保留上一份快照，
 * 从未加载过则消费方回落环境变量默认。候选链只做组内 data-id 回落：所有查询都固定用
 * 订阅自身的 group，不跨组回退，也不在组内造别的组名。</p>
 *
 * <p>链上每一条 data-id 都挂同一份内存监听器。回调不直接信任推送内容，而是重新跑
 * 整链解析（{@link #resolveConfigContent}）后写入快照。只挂当时生效的那一条就要在
 * 泳道增删时换绑监听器；两条全挂、事件到达时整链重解析，用一次多余的服务端查询换掉
 * 换绑状态机，并覆盖「泳道被删后回落主配置」和「泳道缺失期间主配置变更」两类事件。</p>
 *
 * <p>自 alphafrog common 模块同名类复制（多项目约定：先复制、暂不公共化），
 * 适配点如下：</p>
 * <ul>
 *   <li>属性前缀 alphafrog.config.nacos 改为 datafrog.config.nacos，组名默认值改为
 *       datafrog-config（Beta 泳道由部署控制器注入 AF_CONFIG_NACOS_GROUP=datafrog-beta-config）。</li>
 *   <li>去掉原版的单订阅旧路径（alphafrog 的 agent.flow.code-refine 遗留键），DataFrog 没有这份历史，
 *       只认 subscriptions 列表。</li>
 *   <li>配置变更经这份内存监听器进入进程快照；订阅只认 dataId 与 group。</li>
 *   <li>原版用 Lombok 打日志，本仓库不用 Lombok，换显式 Logger。</li>
 * </ul>
 */
@Component
public class NacosRuntimeConfigListener implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(NacosRuntimeConfigListener.class);

    @Value("${datafrog.config.nacos.server-addr:127.0.0.1:8848}")
    private String serverAddr;

    @Value("${datafrog.config.nacos.namespace:}")
    private String namespace;

    @Value("${datafrog.config.nacos.group:datafrog-config}")
    private String group;

    @Value("${datafrog.config.nacos.enabled:false}")
    private boolean enabled;

    /** 泳道隔离变量（由 Beta 控制器注入容器）：非空表示容器跑在某条泳道上，配置解析先查 "{scopeId}.{dataId}" 再回落主 dataId。 */
    private static final String LANE_SCOPE_PROPERTY = "AF_LANE_TRAFFIC_SCOPE_ID";

    private final ObjectMapper objectMapper;
    private final Environment environment;
    private final DatafrogRuntimeConfigLoader runtimeConfigLoader;
    private ConfigService configService;
    private final List<Subscription> activeSubscriptions = new ArrayList<>();
    private final Map<String, String> lastAppliedContentBySubscription = new LinkedHashMap<>();
    private volatile boolean running;

    @Autowired
    public NacosRuntimeConfigListener(ObjectProvider<ObjectMapper> objectMapperProvider, Environment environment,
                             DatafrogRuntimeConfigLoader runtimeConfigLoader) {
        this(objectMapperProvider.getIfAvailable(ObjectMapper::new), environment, runtimeConfigLoader);
    }

    public NacosRuntimeConfigListener(ObjectMapper objectMapper, Environment environment,
                             DatafrogRuntimeConfigLoader runtimeConfigLoader) {
        this.objectMapper = objectMapper;
        this.environment = environment;
        this.runtimeConfigLoader = Objects.requireNonNull(runtimeConfigLoader, "DatafrogRuntimeConfigLoader 不能为空");
    }

    /**
     * 在容器开始接流量之前把 Nacos 生效内容写入进程快照。
     *
     * <p>{@link SmartLifecycle} 默认比 Web / Dubbo 更早启动，加载器 Bean 此时已经构造完成。</p>
     */
    @Override
    public void start() {
        if (running) {
            return;
        }
        init();
        running = true;
    }

    @Override
    public void stop() {
        destroy();
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    @Override
    public int getPhase() {
        return 0;
    }

    public void init() {
        if (!enabled) {
            log.info("[NacosRuntimeConfigListener] 未启用，跳过初始化");
            return;
        }
        List<Subscription> subscriptions = resolveSubscriptions();
        if (subscriptions.isEmpty()) {
            log.warn("[NacosRuntimeConfigListener] 未配置有效订阅，跳过初始化");
            return;
        }

        try {
            if (configService == null) {
                Properties properties = new Properties();
                properties.put("serverAddr", serverAddr);
                if (namespace != null && !namespace.isBlank()) {
                    properties.put("namespace", namespace);
                }
                this.configService = NacosFactory.createConfigService(properties);
            }

            for (Subscription subscription : subscriptions) {
                subscribe(subscription);
            }
        } catch (NacosException e) {
            log.error("[NacosRuntimeConfigListener] Nacos 初始化失败", e);
        }
    }

    @PreDestroy
    public void destroy() {
        if (configService != null) {
            try {
                configService.shutDown();
            } catch (NacosException e) {
                log.warn("[NacosRuntimeConfigListener] 关闭 Nacos 客户端异常", e);
            }
            configService = null;
        }
    }

    List<Subscription> resolveSubscriptions() {
        List<Subscription> subscriptions = Binder.get(environment)
                .bind("datafrog.config.nacos.subscriptions",
                        org.springframework.boot.context.properties.bind.Bindable.listOf(Subscription.class))
                .orElseGet(ArrayList::new);
        List<Subscription> valid = new ArrayList<>();
        for (Subscription subscription : subscriptions) {
            if (subscription == null || isBlank(subscription.getDataId())) {
                continue;
            }
            if (isBlank(subscription.getGroup())) {
                subscription.setGroup(group);
            }
            valid.add(subscription);
        }
        return valid;
    }

    private void subscribe(Subscription subscription) throws NacosException {
        String subscriptionGroup = isBlank(subscription.getGroup()) ? group : subscription.getGroup();
        List<String> candidates = candidateDataIds(subscription);
        ResolvedConfig resolved = resolveConfigContent(subscription);
        applyResolvedConfig(subscription, resolved, "initial-load");

        Listener listener = newInMemoryListener(subscription, subscriptionGroup);
        for (String candidate : candidates) {
            configService.addListener(candidate, subscriptionGroup, listener);
        }
        synchronized (activeSubscriptions) {
            activeSubscriptions.add(subscription);
        }
        log.info("[NacosRuntimeConfigListener] 已订阅 Nacos 配置 server={} dataId={} 候选链={} group={}",
                serverAddr, subscription.getDataId(), candidates, subscriptionGroup);
    }

    /**
     * 一份内存监听器：链上每条 data-id 都挂它，回调时整链重解析并刷新进程快照。
     */
    private Listener newInMemoryListener(Subscription subscription, String subscriptionGroup) {
        return new Listener() {
            @Override
            public Executor getExecutor() {
                return null;
            }

            @Override
            public void receiveConfigInfo(String config) {
                log.info("[NacosRuntimeConfigListener] 收到配置推送 逻辑dataId={}", subscription.getDataId());
                try {
                    ResolvedConfig latest = resolveConfigContent(subscription);
                    applyResolvedConfig(subscription, latest, "listener");
                } catch (Exception e) {
                    log.error("[NacosRuntimeConfigListener] 监听回调整链重解析失败 dataId={} 候选链={} group={}",
                            subscription.getDataId(), candidateDataIds(subscription), subscriptionGroup, e);
                }
            }
        };
    }

    /**
     * 候选 data-id 链（组内回落，不跨组）：
     * 设了 AF_LANE_TRAFFIC_SCOPE_ID 时 = ["{scopeId}.{dataId}", "{dataId}"]
     * （如 lane-demo.datafrog-runtime.json → datafrog-runtime.json）；未设时 = ["{dataId}"]。
     * 所有查询都用订阅自身的 group（默认 datafrog-config，来自 @Value/订阅配置）。
     */
    private List<String> candidateDataIds(Subscription subscription) {
        List<String> candidates = new ArrayList<>();
        String scopeId = laneScopeId();
        if (!scopeId.isBlank()) {
            candidates.add(scopeId + "." + subscription.getDataId());
        }
        candidates.add(subscription.getDataId());
        return candidates;
    }

    private String laneScopeId() {
        String scopeId = environment == null ? null : environment.getProperty(LANE_SCOPE_PROPERTY);
        return scopeId == null ? "" : scopeId.trim();
    }

    /**
     * 按候选顺序逐条 getConfig，第一条非 null 且非 blank 的内容生效；整链都空返回 content=null。
     * 方法内不吞异常：getConfig 抛出的 NacosException 原样上抛。
     */
    private ResolvedConfig resolveConfigContent(Subscription subscription) throws NacosException {
        String subscriptionGroup = isBlank(subscription.getGroup()) ? group : subscription.getGroup();
        for (String candidate : candidateDataIds(subscription)) {
            String content = configService.getConfig(candidate, subscriptionGroup, 5000);
            if (content != null && !content.isBlank()) {
                return new ResolvedConfig(content, candidate);
            }
        }
        return new ResolvedConfig(null, null);
    }

    /** resolveConfigContent 的结果：content 为最终生效内容（整链为空时为 null），effectiveDataId 为它来自候选链的哪一条。 */
    private record ResolvedConfig(String content, String effectiveDataId) {
        boolean hasContent() {
            return content != null && !content.isBlank();
        }
    }

    /**
     * 应用整链解析结果（初始加载 / 监听器回调共用）：
     * 有内容写入进程快照；整链为空时打 error 日志并保留上一份快照。
     */
    private void applyResolvedConfig(Subscription subscription, ResolvedConfig resolved, String source) {
        if (resolved.hasContent()) {
            applySnapshotIfChanged(subscription, resolved.content(), resolved.effectiveDataId(), source);
            return;
        }
        String subscriptionGroup = isBlank(subscription.getGroup()) ? group : subscription.getGroup();
        log.error("[NacosRuntimeConfigListener] 配置候选链全部为空 dataId={} 候选链={} group={} source={}，"
                        + "保留上一份进程快照，等待候选链恢复或由消费方回落默认",
                subscription.getDataId(), candidateDataIds(subscription), subscriptionGroup, source);
    }

    private void applySnapshotIfChanged(Subscription subscription, String configContent, String effectiveDataId,
                                        String source) {
        String key = subscriptionKey(subscription);
        synchronized (lastAppliedContentBySubscription) {
            String lastApplied = lastAppliedContentBySubscription.get(key);
            if (configContent.equals(lastApplied)) {
                return;
            }
            try {
                objectMapper.readTree(configContent);
            } catch (IOException e) {
                log.error("[NacosRuntimeConfigListener] 配置不是合法 JSON，保留上一份快照 dataId={} source={}",
                        subscription.getDataId(), source, e);
                return;
            }
            runtimeConfigLoader.applyRawJson(configContent.getBytes(StandardCharsets.UTF_8));
            lastAppliedContentBySubscription.put(key, configContent);
            log.info("[NacosRuntimeConfigListener] 配置快照已刷新 dataId={} effectiveDataId={} source={}",
                    subscription.getDataId(), effectiveDataId, source);
        }
    }

    private String subscriptionKey(Subscription subscription) {
        String subscriptionGroup = isBlank(subscription.getGroup()) ? group : subscription.getGroup();
        return subscription.getDataId() + "\n" + subscriptionGroup;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    public static class Subscription {
        private String dataId;
        private String group;

        public String getDataId() {
            return dataId;
        }

        public void setDataId(String dataId) {
            this.dataId = dataId;
        }

        public String getGroup() {
            return group;
        }

        public void setGroup(String group) {
            this.group = group;
        }
    }
}
