package world.willfrog.datafrog.server.task;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunMessage;
import world.willfrog.datafrog.server.client.AgentRunClient;
import world.willfrog.datafrog.server.client.AuthValidationClient;
import world.willfrog.datafrog.server.client.CreditClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskCreditSupportTest {

    private AuthValidationClient authValidationClient;
    private CreditClient creditClient;
    private AgentRunClient agentRunClient;
    private TaskCreditSupport support;
    private RecordingTerminalWriter writer;

    @BeforeEach
    void setUp() {
        authValidationClient = mock(AuthValidationClient.class);
        creditClient = mock(CreditClient.class);
        agentRunClient = mock(AgentRunClient.class);
        support = new TaskCreditSupport(authValidationClient, creditClient, agentRunClient);
        writer = new RecordingTerminalWriter();
    }

    @Test
    void validateSessionReturnsClientResult() {
        when(authValidationClient.validate("token"))
                .thenReturn(AuthValidationClient.AuthValidationResult.valid("7"));

        AuthValidationClient.AuthValidationResult result = support.validateSession("token");

        assertTrue(result.isValid());
        assertEquals("7", result.getUserId());
    }

    @Test
    void validateSessionWrapsTimeout() {
        when(authValidationClient.validate("token")).thenThrow(new RuntimeException("no response"));

        TaskCreditSupport.AuthUnavailableException thrown = assertThrows(
                TaskCreditSupport.AuthUnavailableException.class,
                () -> support.validateSession("token"));
        assertEquals("auth validation did not respond", thrown.getMessage());
    }

    @Test
    void debitTimeoutReturnsTimeoutReceipt() {
        when(creditClient.debit("7", 25, "task-1")).thenThrow(new RuntimeException("no response"));

        CreditClient.CreditChangeResult result = support.debit("7", 25, "task-1");

        assertFalse(result.isOk());
        assertEquals("CREDIT_DEBIT_TIMEOUT", result.getErrorCode());
        assertEquals("credit debit did not respond", result.getMessage());
        assertEquals("CREDIT_DEBIT_TIMEOUT", TaskCreditSupport.mapDebitFailureCode(result));
    }

    @Test
    void settleTimeoutReturnsNull() {
        when(creditClient.settle("7", 25, 15, "task-1")).thenThrow(new RuntimeException("no response"));

        assertNull(support.settle("7", 25, 15, "task-1"));
    }

    @Test
    void createRunUsesFiveArgClientThatDefaultsGenerateArtifactsTrue() {
        when(agentRunClient.createRun(eq("7"), eq("do work"), eq("{}"), eq("task-1"), nullable(String.class)))
                .thenReturn(AgentRunMessage.newBuilder().setId("run-1").build());

        AgentRunMessage run = support.createRun("7", "do work", "{}", "task-1", null);

        assertEquals("run-1", run.getId());
        verify(agentRunClient).createRun(eq("7"), eq("do work"), eq("{}"), eq("task-1"), isNull());
        verify(agentRunClient, never()).createRun(
                anyString(), anyString(), anyString(), anyString(), nullable(String.class), anyBoolean());
    }

    @Test
    void markTerminalThenSettleWritesCreditSettledOnlyOnOk() {
        when(creditClient.settle("7", 25, 15, "task-ok"))
                .thenReturn(CreditClient.CreditChangeResult.ok(85));

        boolean won = support.markTerminalThenSettle(writer, "7", "task-ok", 25, 15,
                "SUCCEEDED", "run-1", null, null, false);

        assertTrue(won);
        assertEquals(1, writer.terminalCalls);
        assertEquals(0, writer.lastCreditSettledOnTerminal);
        assertEquals(Integer.valueOf(15), writer.creditSettledWritten);
        verify(creditClient).settle("7", 25, 15, "task-ok");
    }

    @Test
    void markTerminalThenSettleSkipsSettleWhenTerminalUpdateLosesRace() {
        writer.terminalUpdateRows = 0;

        boolean won = support.markTerminalThenSettle(writer, "7", "task-race", 25, 15,
                "SUCCEEDED", "run-1", null, null, false);

        assertFalse(won);
        assertEquals(1, writer.terminalCalls);
        assertNull(writer.creditSettledWritten);
        verify(creditClient, never()).settle(anyString(), anyInt(), anyInt(), anyString());
    }

    @Test
    void markTerminalThenSettleKeepsCreditSettledAtZeroWhenSettleNotOk() {
        when(creditClient.settle("7", 25, 15, "task-fail"))
                .thenReturn(CreditClient.CreditChangeResult.fail(
                        CreditClient.CreditChangeResult.INSUFFICIENT_CREDITS, "余额不足", 0));

        boolean won = support.markTerminalThenSettle(writer, "7", "task-fail", 25, 15,
                "SUCCEEDED", "run-1", null, null, false);

        assertTrue(won);
        assertEquals(0, writer.lastCreditSettledOnTerminal);
        assertNull(writer.creditSettledWritten);
    }

    @Test
    void prechargeCreditsIsTwentyFive() {
        assertEquals(25, TaskCreditSupport.PRECHARGE_CREDITS);
        assertEquals(5, TaskCreditSupport.SURCHARGE_CREDITS);
        assertEquals(20, TaskCreditSupport.INFERENCE_FLOOR_CREDITS);
    }

    private static final class RecordingTerminalWriter implements TaskCreditSupport.TerminalWriter {
        int terminalUpdateRows = 1;
        int terminalCalls;
        int lastCreditSettledOnTerminal = -1;
        Integer creditSettledWritten;

        @Override
        public int updateTerminal(String status, String runId, String errorCode, String errorMessage,
                                  boolean incomplete) {
            terminalCalls++;
            lastCreditSettledOnTerminal = 0;
            return terminalUpdateRows;
        }

        @Override
        public void updateCreditSettled(String taskId, int amount) {
            creditSettledWritten = amount;
        }
    }
}
