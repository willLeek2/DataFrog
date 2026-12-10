package world.willfrog.datafrog.server.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import world.willfrog.datafrog.server.config.DatafrogRuntimeConfigLoader;

/**
 * AuthValidationClient 的进程内直通实现，供单测构造。
 *
 * 行为规则：
 *   - 生效的直通用户标识为空（默认）时，一切凭证都判无效；
 *   - 生效值为非空用户标识时，任何非空 session_token 都视为该用户通过校验。
 *
 * 生效值的取法：热配置优先、环境变量在热配置缺键时回退。
 * 热配置写没写这个键按「键是否存在」判断（空串是有效热值，表示一切判无效）。
 *
 * 结果空值使用空字符串。凭证为空时说明固定为「登录凭证为空」。
 * 生产环境由 {@link RemoteAuthValidationClient} 承担本接口。
 */
public class LocalAuthValidationClient implements AuthValidationClient {

    static final String BLANK_TOKEN_MESSAGE = "登录凭证为空";
    static final String PROVIDER_NOT_CONFIGURED_MESSAGE = "auth validation provider not configured";

    private static final Logger log = LoggerFactory.getLogger(LocalAuthValidationClient.class);

    private final String envPassthroughUserId;
    private final DatafrogRuntimeConfigLoader runtimeConfigLoader;

    public LocalAuthValidationClient(
            @Value("${datafrog.auth.passthrough-user-id:}") String passthroughUserId,
            DatafrogRuntimeConfigLoader runtimeConfigLoader) {
        this.envPassthroughUserId = passthroughUserId == null ? "" : passthroughUserId.trim();
        this.runtimeConfigLoader = runtimeConfigLoader;
    }

    @Override
    public AuthValidationResult validate(String sessionToken) {
        String effective = effectivePassthroughUserId();
        if (effective.isEmpty()) {
            return AuthValidationResult.invalid(PROVIDER_NOT_CONFIGURED_MESSAGE);
        }
        if (sessionToken == null || sessionToken.isEmpty()) {
            return AuthValidationResult.invalid(BLANK_TOKEN_MESSAGE);
        }
        log.info("auth passthrough: token accepted as configured user {}", effective);
        return AuthValidationResult.valid(effective);
    }

    /** 热配置写了该键（含空串）用热值，否则用环境变量值。 */
    private String effectivePassthroughUserId() {
        String hot = runtimeConfigLoader.getHotAuthPassthroughUserId();
        if (hot != null) {
            return hot.trim();
        }
        return envPassthroughUserId;
    }
}
