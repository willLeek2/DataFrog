package world.willfrog.datafrog.server.client;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LocalCreditClientTest {

    private AgentRunClient agentRunClient;
    private LocalCreditClient client;

    @BeforeEach
    void setUp() {
        agentRunClient = mock(AgentRunClient.class);
        client = new LocalCreditClient(agentRunClient);
        when(agentRunClient.getRemainingCredits("7")).thenReturn(100);
        when(agentRunClient.getRemainingCredits("8")).thenReturn(15);
    }

    @Test
    void debitThenSettleWithSameTaskIdBothReturnOk() {
        CreditClient.CreditChangeResult debit = client.debit("7", 40, "task-1");
        CreditClient.CreditChangeResult settle = client.settle("7", 40, 25, "task-1");

        assertOk(debit, 60);
        assertOk(settle, 75);
    }

    @Test
    void sameKeySameParamsReplayReturnsOkAndKeepsFirstRemaining() {
        CreditClient.CreditChangeResult firstDebit = client.debit("7", 30, "k");
        when(agentRunClient.getRemainingCredits("7")).thenReturn(55);
        CreditClient.CreditChangeResult replayDebit = client.debit("7", 30, "k");

        assertOk(firstDebit, 70);
        assertOk(replayDebit, 70);

        CreditClient.CreditChangeResult firstSettle = client.settle("7", 30, 10, "k");
        CreditClient.CreditChangeResult replaySettle = client.settle("7", 30, 10, "k");
        assertOk(firstSettle, 90);
        assertOk(replaySettle, 90);
    }

    @Test
    void sameKeyDifferentAmountReturnsIdempotencyConflict() {
        assertOk(client.debit("7", 10, "k"), 90);

        CreditClient.CreditChangeResult conflict = client.debit("7", 11, "k");
        assertFail(conflict, CreditClient.CreditChangeResult.IDEMPOTENCY_CONFLICT,
                LocalCreditClient.CONFLICT_MESSAGE, 90);
        assertOk(client.debit("7", 10, "k"), 90);
    }

    @Test
    void sameKeyDifferentUserReturnsIdempotencyConflict() {
        assertOk(client.debit("7", 10, "k"), 90);

        CreditClient.CreditChangeResult conflict = client.debit("8", 10, "k");
        assertFail(conflict, CreditClient.CreditChangeResult.IDEMPOTENCY_CONFLICT,
                LocalCreditClient.CONFLICT_MESSAGE, 15);
        assertEquals(15, conflict.getRemainingCredits());
        assertOk(client.debit("7", 10, "k"), 90);
    }

    @Test
    void emptyFieldsAreEmptyStringsNeverNull() {
        CreditClient.CreditChangeResult ok = client.debit("7", 1, "ok-key");
        assertEquals("", ok.getMessage());
        assertEquals(CreditClient.CreditChangeResult.OK, ok.getErrorCode());

        CreditClient.CreditChangeResult invalid = client.debit("", 1, "k");
        assertFalse(invalid.isSuccess());
        assertEquals(LocalCreditClient.INVALID_MESSAGE, invalid.getMessage());
    }

    private static void assertOk(CreditClient.CreditChangeResult result, int remaining) {
        assertTrue(result.isOk());
        assertTrue(result.isSuccess());
        assertEquals(CreditClient.CreditChangeResult.OK, result.getErrorCode());
        assertEquals("", result.getMessage());
        assertEquals(remaining, result.getRemainingCredits());
    }

    private static void assertFail(CreditClient.CreditChangeResult result, String code, String message, int remaining) {
        assertFalse(result.isSuccess());
        assertFalse(result.isOk());
        assertEquals(code, result.getErrorCode());
        assertEquals(message, result.getMessage());
        assertEquals(remaining, result.getRemainingCredits());
    }
}
