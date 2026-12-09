package world.willfrog.datafrog.server.task;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunMessage;
import world.willfrog.datafrog.server.client.AgentRunClient;
import world.willfrog.datafrog.server.client.AuthValidationClient;
import world.willfrog.datafrog.server.client.CreditClient;

/**
 * 生成任务与修改任务共用的受理支撑：登录核验、拉起运行、预扣、结算，
 * 以及「先标终态再结算、成功才写实结金额」的顺序。
 *
 * 两类任务的表映射不同，终态写入经 {@link TerminalWriter} 交给各自的 mapper。
 * 本类不持有生成或修改的任务实体。
 */
@Component
public class TaskCreditSupport {

    private static final Logger log = LoggerFactory.getLogger(TaskCreditSupport.class);

    /** 附加费：按「每次生产除推理费用外额外加 3 到 5 美分」取上限，积分与美分换算比例待定。 */
    public static final int SURCHARGE_CREDITS = 5;
    /** 推理费预估下限，用于受理时预扣。积分与美分的换算比例确定后，再按新的计算方式调整本数值。 */
    public static final int INFERENCE_FLOOR_CREDITS = 20;
    public static final int PRECHARGE_CREDITS = INFERENCE_FLOOR_CREDITS + SURCHARGE_CREDITS;

    private static final String ERR_INTERNAL = "INTERNAL";
    private static final String ERR_CREDIT_INSUFFICIENT = "CREDIT_INSUFFICIENT";
    private static final String ERR_CREDIT_DEBIT_TIMEOUT = "CREDIT_DEBIT_TIMEOUT";

    private final AuthValidationClient authValidationClient;
    private final CreditClient creditClient;
    private final AgentRunClient agentRunClient;

    public TaskCreditSupport(AuthValidationClient authValidationClient,
                             CreditClient creditClient,
                             AgentRunClient agentRunClient) {
        this.authValidationClient = authValidationClient;
        this.creditClient = creditClient;
        this.agentRunClient = agentRunClient;
    }

    /**
     * 校验登录态。调用无响应时抛 {@link AuthUnavailableException}，
     * 调用方按创建或查询各自的错误码映射。
     */
    public AuthValidationClient.AuthValidationResult validateSession(String sessionToken) {
        try {
            return authValidationClient.validate(sessionToken);
        } catch (RuntimeException e) {
            log.warn("auth validation did not respond: err={}", e.toString());
            throw new AuthUnavailableException("auth validation did not respond", e);
        }
    }

    /**
     * 受理时预扣。idempotencyKey 填任务编号。调用无响应时返回超时失败回执，不向外抛。
     */
    public CreditClient.CreditChangeResult debit(String userId, int amount, String taskId) {
        try {
            return creditClient.debit(userId, amount, taskId);
        } catch (RuntimeException e) {
            log.warn("credit debit did not respond: task={} err={}", taskId, e.toString());
            return CreditClient.CreditChangeResult.fail(
                    ERR_CREDIT_DEBIT_TIMEOUT, "credit debit did not respond", 0);
        }
    }

    /**
     * 终态结算：实结 settledAmount，预扣与实结之差回补给用户。
     * 调用无响应或非 OK 时返回该回执（无响应为 null），调用方只在 OK 时写 credit_settled。
     */
    public CreditClient.CreditChangeResult settle(String userId, int charged, int settled, String taskId) {
        try {
            CreditClient.CreditChangeResult settleResult =
                    creditClient.settle(userId, charged, settled, taskId);
            if (settleResult == null || !settleResult.isOk()) {
                log.warn("credit settle returned non-OK, credit_settled stays 0: task={} code={} message={}",
                        taskId,
                        settleResult == null ? "" : settleResult.getErrorCode(),
                        settleResult == null ? "" : settleResult.getMessage());
            }
            return settleResult;
        } catch (RuntimeException e) {
            log.warn("credit settle did not respond, credit_settled stays 0: task={} err={}",
                    taskId, e.toString());
            return null;
        }
    }

    /**
     * 拉起一次受控运行。幂等键填任务编号。
     * 走五参入口，generate_artifacts 由客户端默认置 true，交付产物走附件通道。
     */
    public AgentRunMessage createRun(String userId, String message, String contextJson,
                                     String idempotencyKey, String stageConfigJson) {
        return agentRunClient.createRun(userId, message, contextJson, idempotencyKey, stageConfigJson);
    }

    /**
     * 先把任务标成终态且 credit_settled 保持 0，再调用结算。
     * 结算返回 OK 后写入实结金额；失败或调用无响应时不写该列。
     * {@link TerminalWriter#updateTerminal} 带非终态守卫，并发惰性推进只有一个能写上；
     * 写不上的跳过结算并返回 false，防止重复 settle。
     */
    public boolean markTerminalThenSettle(TerminalWriter writer, String userId, String taskId,
                                          int chargedCredits, int settledCredits,
                                          String status, String runId,
                                          String errorCode, String errorMessage,
                                          boolean incomplete) {
        int updated = writer.updateTerminal(status, runId, errorCode, errorMessage, incomplete);
        if (updated == 0) {
            log.info("terminal update lost to concurrent finalization, settle skipped: task={} to={}",
                    taskId, status);
            return false;
        }
        CreditClient.CreditChangeResult settleResult = settle(userId, chargedCredits, settledCredits, taskId);
        if (settleResult != null && settleResult.isOk()) {
            writer.updateCreditSettled(taskId, settledCredits);
        }
        return true;
    }

    /**
     * 预扣失败或无响应时把已插入的任务标成失败终态，不拉起运行，也不调用结算。
     */
    public void markFailedWithoutSettle(TerminalWriter writer, String failedStatus,
                                        String errorCode, String errorMessage) {
        writer.updateTerminal(failedStatus, null, errorCode, errorMessage, false);
    }

    /** 预扣非 OK 回执映射到任务错误码：余额不足走 CREDIT_INSUFFICIENT，其余透传远程码。 */
    public static String mapDebitFailureCode(CreditClient.CreditChangeResult result) {
        if (result == null || result.getErrorCode().isEmpty()) {
            return ERR_INTERNAL;
        }
        if (CreditClient.CreditChangeResult.INSUFFICIENT_CREDITS.equals(result.getErrorCode())) {
            return ERR_CREDIT_INSUFFICIENT;
        }
        return result.getErrorCode();
    }

    /**
     * 两类任务表的终态写入适配。生成任务与修改任务各自实现，把字段落到自己的 mapper。
     */
    public interface TerminalWriter {
        /**
         * 把任务标成终态；内存中 credit_settled 置 0。
         * 返回更新行数；0 表示并发已有一路写上。
         * runId 为 null 时保留任务上已有的运行编号。
         */
        int updateTerminal(String status, String runId, String errorCode, String errorMessage, boolean incomplete);

        /** 远程结算成功后写入实结金额。 */
        void updateCreditSettled(String taskId, int amount);
    }

    /** 登录核验调用无响应。 */
    public static final class AuthUnavailableException extends RuntimeException {
        public AuthUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
