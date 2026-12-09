package world.willfrog.datafrog.server.client;

/**
 * 积分读写契约。
 *
 * 生产环境由 {@link RemoteCreditClient} 调用主仓库 {@code AgentDubboService}
 * （group=langchain）：{@code GetCredits} 读剩余积分（总额减已用，
 * 取值字段 remaining_credits；与 alphafrog_user.credit 列不是同一数据源），
 * {@code DebitCredits} 预扣，{@code SettleCredits} 结算。
 *
 * debit / settle 的返回形态与主仓库 {@code AgentCreditChangeResponse} 对齐：
 * success、error_code、message、remaining_credits。error_code 取值
 * OK、INVALID_ARGUMENT、USER_NOT_FOUND、INSUFFICIENT_CREDITS、IDEMPOTENCY_CONFLICT。
 * 空字符串字段使用空串，不使用 null。
 */
public interface CreditClient {

    /** 用户当前剩余积分。取 GetCredits 的 remaining_credits（总额减已用）。 */
    int getRemainingCredits(String userId);

    /**
     * 受理时预扣。idempotencyKey 填任务编号。
     * 预扣回执与结算回执分命名空间，同一任务编号可以先预扣再结算。
     */
    CreditChangeResult debit(String userId, int amount, String idempotencyKey);

    /**
     * 终态结算：实结 settledAmount，预扣与实结之差回补给用户。
     * 未拉起运行的任务 settledAmount 传 0，即预扣全额回补。
     */
    CreditChangeResult settle(String userId, int chargedAmount, int settledAmount, String idempotencyKey);

    /**
     * 预扣与结算的结构化结果，字段与主仓库 AgentCreditChangeResponse 相同。
     */
    final class CreditChangeResult {
        public static final String OK = "OK";
        public static final String INVALID_ARGUMENT = "INVALID_ARGUMENT";
        public static final String USER_NOT_FOUND = "USER_NOT_FOUND";
        public static final String INSUFFICIENT_CREDITS = "INSUFFICIENT_CREDITS";
        public static final String IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";

        private final boolean success;
        private final String errorCode;
        private final String message;
        private final int remainingCredits;

        private CreditChangeResult(boolean success, String errorCode, String message, int remainingCredits) {
            this.success = success;
            this.errorCode = errorCode == null ? "" : errorCode;
            this.message = message == null ? "" : message;
            this.remainingCredits = remainingCredits;
        }

        public static CreditChangeResult ok(int remainingCredits) {
            return new CreditChangeResult(true, OK, "", remainingCredits);
        }

        public static CreditChangeResult fail(String errorCode, String message, int remainingCredits) {
            return new CreditChangeResult(false, errorCode, message, remainingCredits);
        }

        public boolean isSuccess() {
            return success;
        }

        public boolean isOk() {
            return success && OK.equals(errorCode);
        }

        public String getErrorCode() {
            return errorCode;
        }

        public String getMessage() {
            return message;
        }

        public int getRemainingCredits() {
            return remainingCredits;
        }
    }
}
