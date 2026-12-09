package world.willfrog.datafrog.server.client;

import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.frontend.idl.FrontendSessionService;
import world.willfrog.alphafrogmicro.frontend.idl.ValidateUserSessionRequest;
import world.willfrog.alphafrogmicro.frontend.idl.ValidateUserSessionResponse;

/**
 * AuthValidationClient 的远程实现。
 *
 * 经 group=frontend、protocol=tri 的 FrontendSessionService 调用 ValidateUserSession。
 * 启动时不检查提供方是否在线（check=false），超时 8000 毫秒，失败重试 1 次。
 */
@Component
public class RemoteAuthValidationClient implements AuthValidationClient {

    @DubboReference(group = "frontend", protocol = "tri", check = false, timeout = 8000, retries = 1)
    private FrontendSessionService frontendSessionService;

    @Override
    public AuthValidationResult validate(String sessionToken) {
        ValidateUserSessionRequest request = ValidateUserSessionRequest.newBuilder()
                .setSessionToken(sessionToken == null ? "" : sessionToken)
                .build();
        ValidateUserSessionResponse response = frontendSessionService.validateUserSession(request);
        if (response.getValid()) {
            return AuthValidationResult.valid(response.getUserId());
        }
        return AuthValidationResult.invalid(response.getMessage());
    }
}
