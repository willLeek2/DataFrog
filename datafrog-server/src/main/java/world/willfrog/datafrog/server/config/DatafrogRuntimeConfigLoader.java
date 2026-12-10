package world.willfrog.datafrog.server.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import world.willfrog.datafrog.server.semanticindex.SemanticIndexSettings;

import java.util.Optional;

/**
 * 运行时热配置加载器。
 *
 * <p>Nacos 内存监听器把生效 JSON 交给 {@link #applyRawJson(byte[])}，
 * 解析成 {@link DatafrogRuntimeConfig} 后作为进程快照。语义索引相关的键推进
 * SemanticIndexSettings，登录态直通键经 {@link #getHotAuthPassthroughUserId()}
 * 供 AuthValidationClient 取值。导出限额、维护名单、清扫间隔由
 * {@link #current()} 提供给对应消费方。</p>
 *
 * <p>读不到快照或解析失败时保持现状：已应用的覆盖不清空，各消费方继续用最后一次
 * 生效值；从未读到过则一切回退环境变量默认。</p>
 *
 * <p>alphafrog 的同款加载器还会把加载状态经 Redis 上报（ConfigLoadStateReporter）；
 * DataFrog 尚未接 Redis，该上报未一并复制。</p>
 */
@Component
public class DatafrogRuntimeConfigLoader {

    private static final Logger log = LoggerFactory.getLogger(DatafrogRuntimeConfigLoader.class);

    private final ObjectMapper objectMapper;
    private final SemanticIndexSettings semanticIndexSettings;
    private volatile DatafrogRuntimeConfig current;
    private final Object reloadLock = new Object();
    /**
     * Nacos 配置 JSON 是 camelCase。解析整份内容时用这份 mapper，不跟应用里可能被改成
     * 其它命名策略的 ObjectMapper 走同一套命名。
     */
    private volatile ObjectMapper jsonMapper;

    public DatafrogRuntimeConfigLoader(ObjectMapper objectMapper, SemanticIndexSettings semanticIndexSettings) {
        this.objectMapper = objectMapper;
        this.semanticIndexSettings = semanticIndexSettings;
    }

    /** 当前已加载的热配置，从未读到过时返回 empty。 */
    public Optional<DatafrogRuntimeConfig> current() {
        return Optional.ofNullable(current);
    }

    /**
     * 登录态直通用户标识的热值：热配置里写了 authPassthroughUserId 键（含空串）回该值，
     * 键不存在或从未读到过回 null——null 表示「没有热值」，调用方回退环境变量。
     */
    public String getHotAuthPassthroughUserId() {
        DatafrogRuntimeConfig cfg = current;
        return cfg == null ? null : cfg.getAuthPassthroughUserId();
    }

    /**
     * 用 Nacos 监听器给出的 JSON 字节刷新进程快照。
     *
     * <p>解析失败时保留上一份快照。未知字段忽略，旧配置里多出来的键不会让刷新失败。</p>
     */
    public void applyRawJson(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return;
        }
        synchronized (reloadLock) {
            try {
                DatafrogRuntimeConfig parsed = jsonMapper().readValue(bytes, DatafrogRuntimeConfig.class);
                PlaceholderResolver.resolve(parsed);
                this.current = parsed;
                semanticIndexSettings.overrideQdrant(
                        parsed.getQdrantHost(), parsed.getQdrantPort(), parsed.getQdrantCollection());
                semanticIndexSettings.overrideEmbedding(
                        parsed.getEmbeddingBaseUrl(), parsed.getEmbeddingApiKey(),
                        parsed.getEmbeddingModel(), parsed.getEmbeddingDim());
                log.info("[DatafrogRuntimeConfigLoader] 已刷新运行时热配置快照");
            } catch (Exception e) {
                log.error("[DatafrogRuntimeConfigLoader] 刷新快照失败: {}", e.getMessage());
            }
        }
    }

    private ObjectMapper jsonMapper() {
        ObjectMapper cached = jsonMapper;
        if (cached != null) {
            return cached;
        }
        synchronized (reloadLock) {
            if (jsonMapper == null) {
                ObjectMapper copy = objectMapper.copy();
                copy.setPropertyNamingStrategy(PropertyNamingStrategies.LOWER_CAMEL_CASE);
                copy.configure(com.fasterxml.jackson.databind.DeserializationFeature
                        .FAIL_ON_UNKNOWN_PROPERTIES, false);
                jsonMapper = copy;
            }
            return jsonMapper;
        }
    }
}
