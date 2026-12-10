package world.willfrog.datafrog.server.client;

/**
 * 登录态校验契约。创建生成任务前必须先经本接口确认调用者身份。
 *
 * 生产环境由 {@link RemoteAuthValidationClient} 调用主仓库
 * {@code FrontendSessionService.ValidateUserSession}（group=frontend，protocol=tri）。
 * 成功时 valid=true，user_id 为十进制用户编号字符串，message 为空串；
 * 失败时 valid=false，user_id 为空串，message 为服务端返回的说明。
 * 空值一律使用空字符串，不使用 null。
 */
public interface AuthValidationClient {

    /**
     * 校验登录态凭证。
     *
     * @return 校验结果；valid 为 true 时 userId 为十进制用户编号字符串
     */
    AuthValidationResult validate(String sessionToken);

    final class AuthValidationResult {
        private final boolean valid;
        private final String userId;
        private final String message;

        private AuthValidationResult(boolean valid, String userId, String message) {
            this.valid = valid;
            this.userId = userId == null ? "" : userId;
            this.message = message == null ? "" : message;
        }

        public static AuthValidationResult valid(String userId) {
            return new AuthValidationResult(true, userId, "");
        }

        public static AuthValidationResult invalid(String message) {
            return new AuthValidationResult(false, "", message);
        }

        public boolean isValid() {
            return valid;
        }

        public String getUserId() {
            return userId;
        }

        public String getMessage() {
            return message;
        }
    }
}
