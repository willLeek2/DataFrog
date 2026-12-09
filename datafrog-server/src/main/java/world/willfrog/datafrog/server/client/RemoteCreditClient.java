package world.willfrog.datafrog.server.client;

import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.agent.idl.AgentCreditChangeResponse;
import world.willfrog.alphafrogmicro.agent.idl.AgentDubboService;
import world.willfrog.alphafrogmicro.agent.idl.DebitCreditsRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentCreditsRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentCreditsResponse;
import world.willfrog.alphafrogmicro.agent.idl.SettleCreditsRequest;

/**
 * CreditClient 的远程实现。
 *
 * 经 group=langchain 的 AgentDubboService 调用 GetCredits、DebitCredits、SettleCredits。
 * 剩余积分取 GetCredits 的 remaining_credits（总额减已用）。
 * 启动时不检查提供方是否在线（check=false），超时 8000 毫秒，失败重试 1 次。
 */
@Component
public class RemoteCreditClient implements CreditClient {

    @DubboReference(group = "langchain", check = false, timeout = 8000, retries = 1)
    private AgentDubboService agentDubboService;

    @Override
    public int getRemainingCredits(String userId) {
        GetAgentCreditsResponse response = agentDubboService.getCredits(
                GetAgentCreditsRequest.newBuilder()
                        .setUserId(emptyIfNull(userId))
                        .build());
        return response.getRemainingCredits();
    }

    @Override
    public CreditChangeResult debit(String userId, int amount, String idempotencyKey) {
        AgentCreditChangeResponse response = agentDubboService.debitCredits(
                DebitCreditsRequest.newBuilder()
                        .setUserId(emptyIfNull(userId))
                        .setAmount(amount)
                        .setIdempotencyKey(emptyIfNull(idempotencyKey))
                        .build());
        return map(response);
    }

    @Override
    public CreditChangeResult settle(String userId, int chargedAmount, int settledAmount, String idempotencyKey) {
        AgentCreditChangeResponse response = agentDubboService.settleCredits(
                SettleCreditsRequest.newBuilder()
                        .setUserId(emptyIfNull(userId))
                        .setChargedAmount(chargedAmount)
                        .setSettledAmount(settledAmount)
                        .setIdempotencyKey(emptyIfNull(idempotencyKey))
                        .build());
        return map(response);
    }

    private static CreditChangeResult map(AgentCreditChangeResponse response) {
        if (response.getSuccess()) {
            return CreditChangeResult.ok(response.getRemainingCredits());
        }
        return CreditChangeResult.fail(
                emptyIfNull(response.getErrorCode()),
                emptyIfNull(response.getMessage()),
                response.getRemainingCredits());
    }

    private static String emptyIfNull(String value) {
        return value == null ? "" : value;
    }
}
