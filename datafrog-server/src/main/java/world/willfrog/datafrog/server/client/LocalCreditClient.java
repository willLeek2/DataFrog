package world.willfrog.datafrog.server.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CreditClient 的进程内记账实现，供单测覆盖 debit: / settle: 命名空间。
 *
 * 余额查询走 AgentRunClient 的 GetCredits。预扣与结算在进程内存里按契约
 * 记账：成功回执按操作命名空间分开，同用户同金额同键重放返回第一次成功后的剩余，
 * 用户或金额不一致返回 IDEMPOTENCY_CONFLICT。
 * 生产环境由 {@link RemoteCreditClient} 承担本接口。
 */
public class LocalCreditClient implements CreditClient {

    static final String INVALID_MESSAGE = "参数不合法";
    static final String CONFLICT_MESSAGE = "防重复编号与已成功的记录不一致";
    static final String INSUFFICIENT_MESSAGE = "余额不足";

    private static final String NS_DEBIT = "debit";
    private static final String NS_SETTLE = "settle";

    private static final Logger log = LoggerFactory.getLogger(LocalCreditClient.class);

    private final AgentRunClient agentRunClient;
    private final ConcurrentHashMap<String, Integer> remainingByUser = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Receipt> receipts = new ConcurrentHashMap<>();

    public LocalCreditClient(AgentRunClient agentRunClient) {
        this.agentRunClient = agentRunClient;
    }

    @Override
    public int getRemainingCredits(String userId) {
        return agentRunClient.getRemainingCredits(userId);
    }

    @Override
    public synchronized CreditChangeResult debit(String userId, int amount, String idempotencyKey) {
        if (isEmpty(userId) || isEmpty(idempotencyKey) || amount < 1) {
            return invalid(userId);
        }
        return apply(NS_DEBIT, userId, idempotencyKey, amount, 0, 0, true);
    }

    @Override
    public synchronized CreditChangeResult settle(String userId, int chargedAmount, int settledAmount,
                                                 String idempotencyKey) {
        if (isEmpty(userId) || isEmpty(idempotencyKey) || chargedAmount < 0 || settledAmount < 0) {
            return invalid(userId);
        }
        return apply(NS_SETTLE, userId, idempotencyKey, 0, chargedAmount, settledAmount, false);
    }

    private CreditChangeResult apply(String namespace, String userId, String idempotencyKey,
                                     int debitAmount, int chargedAmount, int settledAmount, boolean debit) {
        String receiptKey = namespace + ":" + idempotencyKey;
        Receipt existing = receipts.get(receiptKey);
        if (existing != null) {
            if (sameSuccess(existing, userId, debitAmount, chargedAmount, settledAmount, debit)) {
                log.info("credit {} replay: user={} key={} remaining={}",
                        namespace, userId, idempotencyKey, existing.remaining);
                return CreditChangeResult.ok(existing.remaining);
            }
            int remaining = remainingOf(userId);
            log.info("credit {} conflict: user={} key={} remaining={}",
                    namespace, userId, idempotencyKey, remaining);
            return CreditChangeResult.fail(
                    CreditChangeResult.IDEMPOTENCY_CONFLICT, CONFLICT_MESSAGE, remaining);
        }
        int remaining = remainingOf(userId);
        long delta = debit ? -(long) debitAmount : (long) chargedAmount - settledAmount;
        long next = (long) remaining + delta;
        if (next < 0) {
            return CreditChangeResult.fail(
                    CreditChangeResult.INSUFFICIENT_CREDITS, INSUFFICIENT_MESSAGE, remaining);
        }
        if (next > Integer.MAX_VALUE) {
            return CreditChangeResult.fail(
                    CreditChangeResult.INVALID_ARGUMENT, INVALID_MESSAGE, remaining);
        }
        int newRemaining = (int) next;
        remainingByUser.put(userId, newRemaining);
        receipts.put(receiptKey, new Receipt(userId, debitAmount, chargedAmount, settledAmount, newRemaining));
        log.info("credit {} applied: user={} key={} remaining={}",
                namespace, userId, idempotencyKey, newRemaining);
        return CreditChangeResult.ok(newRemaining);
    }

    private CreditChangeResult invalid(String userId) {
        int remaining = isEmpty(userId) ? 0 : remainingOf(userId);
        return CreditChangeResult.fail(CreditChangeResult.INVALID_ARGUMENT, INVALID_MESSAGE, remaining);
    }

    private int remainingOf(String userId) {
        Integer cached = remainingByUser.get(userId);
        if (cached != null) {
            return cached;
        }
        int remote = agentRunClient.getRemainingCredits(userId);
        remainingByUser.put(userId, remote);
        return remote;
    }

    private static boolean sameSuccess(Receipt existing, String userId, int debitAmount,
                                       int chargedAmount, int settledAmount, boolean debit) {
        if (!Objects.equals(existing.userId, userId)) {
            return false;
        }
        if (debit) {
            return existing.debitAmount == debitAmount;
        }
        return existing.chargedAmount == chargedAmount && existing.settledAmount == settledAmount;
    }

    private static boolean isEmpty(String value) {
        return value == null || value.isEmpty();
    }

    private record Receipt(String userId, int debitAmount, int chargedAmount, int settledAmount, int remaining) {
    }
}
