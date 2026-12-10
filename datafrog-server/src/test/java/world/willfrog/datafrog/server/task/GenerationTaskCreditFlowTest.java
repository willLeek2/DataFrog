package world.willfrog.datafrog.server.task;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.alphafrogmicro.agent.idl.AgentArtifactMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunStatusMessage;
import world.willfrog.datafrog.idl.CreateGenerationTaskRequest;
import world.willfrog.datafrog.idl.CreateGenerationTaskResponse;
import world.willfrog.datafrog.idl.GenerationTaskStatus;
import world.willfrog.datafrog.idl.GetGenerationTaskRequest;
import world.willfrog.datafrog.server.client.AgentRunClient;
import world.willfrog.datafrog.server.client.AuthValidationClient;
import world.willfrog.datafrog.server.client.CreditClient;
import world.willfrog.datafrog.server.objectdata.service.DataObjectRegistryService;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GenerationTaskCreditFlowTest {

    private AuthValidationClient authValidationClient;
    private CreditClient creditClient;
    private AgentRunClient agentRunClient;
    private GenerationTaskMapper taskMapper;
    private GenerationTaskServiceImpl service;

    @BeforeEach
    void setUp() {
        authValidationClient = mock(AuthValidationClient.class);
        creditClient = mock(CreditClient.class);
        agentRunClient = mock(AgentRunClient.class);
        taskMapper = mock(GenerationTaskMapper.class);
        GenerationProductStore productStore = mock(GenerationProductStore.class);
        DataObjectRegistryService registryService = mock(DataObjectRegistryService.class);
        TaskCreditSupport taskCreditSupport =
                new TaskCreditSupport(authValidationClient, creditClient, agentRunClient);
        service = new GenerationTaskServiceImpl(
                taskCreditSupport, creditClient, agentRunClient, taskMapper,
                new ProductionResultValidator(), productStore, registryService);
        when(authValidationClient.validate(anyString()))
                .thenReturn(AuthValidationClient.AuthValidationResult.valid("7"));
        when(creditClient.getRemainingCredits("7")).thenReturn(100);
        when(taskMapper.findByClientRequestId(eq("7"), anyString())).thenReturn(null);
        when(taskMapper.insert(any())).thenReturn(1);
        when(taskMapper.updateTerminal(any())).thenReturn(1);
        when(agentRunClient.listRunArtifacts(anyString(), anyString())).thenReturn(List.of(
                AgentArtifactMessage.newBuilder()
                        .setArtifactId("art-1")
                        .setType("run_output")
                        .setName("result.csv")
                        .setContentType("text/csv")
                        .build()));
        when(agentRunClient.downloadArtifact(anyString(), eq("art-1")))
                .thenReturn("trade_date,value\n2020-01-02,1\n".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void authValidationTimeoutDoesNotInsertTask() {
        when(authValidationClient.validate(anyString())).thenThrow(new RuntimeException("no response"));

        CreateGenerationTaskResponse response = service.createGenerationTask(createRequest("req-1"));

        assertEquals("AUTH_VALIDATION_UNAVAILABLE", response.getErrorCode());
        verify(taskMapper, never()).insert(any());
        verify(agentRunClient, never()).createRun(anyString(), anyString(), anyString(), anyString(), nullable(String.class));
    }

    @Test
    void debitTimeoutMarksFailedAndDoesNotLaunch() {
        when(creditClient.debit(eq("7"), eq(GenerationTaskServiceImpl.PRECHARGE_CREDITS), anyString()))
                .thenThrow(new RuntimeException("no response"));

        CreateGenerationTaskResponse response = service.createGenerationTask(createRequest("req-2"));

        ArgumentCaptor<GenerationTaskEntity> terminal = ArgumentCaptor.forClass(GenerationTaskEntity.class);
        verify(taskMapper).updateTerminal(terminal.capture());
        assertEquals("FAILED", terminal.getValue().getStatus());
        assertEquals("CREDIT_DEBIT_TIMEOUT", terminal.getValue().getErrorCode());
        assertEquals(0, terminal.getValue().getCreditSettled());
        assertEquals("CREDIT_DEBIT_TIMEOUT", response.getErrorCode());
        assertEquals(GenerationTaskStatus.FAILED, response.getStatus());
        verify(agentRunClient, never()).createRun(anyString(), anyString(), anyString(), anyString(), nullable(String.class));
        verify(creditClient, never()).settle(anyString(), anyInt(), anyInt(), anyString());
        verify(taskMapper, never()).updateCreditSettled(anyString(), anyInt());
    }

    @Test
    void debitNonOkMarksFailedWithMappedCodeAndDoesNotLaunch() {
        when(creditClient.debit(eq("7"), eq(GenerationTaskServiceImpl.PRECHARGE_CREDITS), anyString()))
                .thenReturn(CreditClient.CreditChangeResult.fail(
                        CreditClient.CreditChangeResult.INSUFFICIENT_CREDITS, "余额不足", 3));

        CreateGenerationTaskResponse response = service.createGenerationTask(createRequest("req-3"));

        ArgumentCaptor<GenerationTaskEntity> terminal = ArgumentCaptor.forClass(GenerationTaskEntity.class);
        verify(taskMapper).updateTerminal(terminal.capture());
        assertEquals("FAILED", terminal.getValue().getStatus());
        assertEquals("CREDIT_INSUFFICIENT", terminal.getValue().getErrorCode());
        assertEquals(0, terminal.getValue().getCreditSettled());
        assertEquals("CREDIT_INSUFFICIENT", response.getErrorCode());
        verify(agentRunClient, never()).createRun(anyString(), anyString(), anyString(), anyString(), nullable(String.class));
        verify(taskMapper, never()).updateCreditSettled(anyString(), anyInt());
    }

    @Test
    void settleOkWritesCreditSettledAfterTerminal() {
        GenerationTaskEntity running = runningTask("task-ok");
        when(taskMapper.findById("task-ok")).thenReturn(running);
        when(agentRunClient.getRunStatus("7", "run-1")).thenReturn(
                AgentRunStatusMessage.newBuilder().setId("run-1").setStatus("COMPLETED")
                        .setTotalCreditsConsumed(10).build());
        when(creditClient.settle(eq("7"), eq(25), eq(15), eq("task-ok")))
                .thenReturn(CreditClient.CreditChangeResult.ok(85));
        when(taskMapper.updateTerminal(any())).thenAnswer(invocation -> {
            GenerationTaskEntity entity = invocation.getArgument(0);
            assertEquals("SUCCEEDED", entity.getStatus());
            assertEquals(Boolean.FALSE, entity.getIncomplete());
            assertEquals(0, entity.getCreditSettled());
            return 1;
        });

        service.getGenerationTask(GetGenerationTaskRequest.newBuilder()
                .setSessionToken("token").setTaskId("task-ok").build());

        verify(taskMapper).updateCreditSettled("task-ok", 15);
    }

    @Test
    void settleNonOkKeepsCreditSettledAtZero() {
        GenerationTaskEntity running = runningTask("task-fail");
        when(taskMapper.findById("task-fail")).thenReturn(running);
        when(agentRunClient.getRunStatus("7", "run-1")).thenReturn(
                AgentRunStatusMessage.newBuilder().setId("run-1").setStatus("COMPLETED")
                        .setTotalCreditsConsumed(10).build());
        when(creditClient.settle(eq("7"), eq(25), eq(15), eq("task-fail")))
                .thenReturn(CreditClient.CreditChangeResult.fail(
                        CreditClient.CreditChangeResult.INSUFFICIENT_CREDITS, "余额不足", 0));

        service.getGenerationTask(GetGenerationTaskRequest.newBuilder()
                .setSessionToken("token").setTaskId("task-fail").build());

        verify(taskMapper).updateTerminal(any());
        verify(taskMapper, never()).updateCreditSettled(anyString(), anyInt());
    }

    @Test
    void settleTimeoutKeepsCreditSettledAtZero() {
        GenerationTaskEntity running = runningTask("task-timeout");
        when(taskMapper.findById("task-timeout")).thenReturn(running);
        when(agentRunClient.getRunStatus("7", "run-1")).thenReturn(
                AgentRunStatusMessage.newBuilder().setId("run-1").setStatus("COMPLETED")
                        .setTotalCreditsConsumed(10).build());
        when(creditClient.settle(eq("7"), eq(25), eq(15), eq("task-timeout")))
                .thenThrow(new RuntimeException("no response"));

        service.getGenerationTask(GetGenerationTaskRequest.newBuilder()
                .setSessionToken("token").setTaskId("task-timeout").build());

        verify(taskMapper).updateTerminal(any());
        verify(taskMapper, never()).updateCreditSettled(anyString(), anyInt());
    }

    @Test
    void debitOkLaunchesRun() {
        when(creditClient.debit(eq("7"), eq(GenerationTaskServiceImpl.PRECHARGE_CREDITS), anyString()))
                .thenReturn(CreditClient.CreditChangeResult.ok(75));
        when(agentRunClient.createRun(eq("7"), anyString(), anyString(), anyString(), nullable(String.class)))
                .thenReturn(AgentRunMessage.newBuilder().setId("run-9").build());

        CreateGenerationTaskResponse response = service.createGenerationTask(createRequest("req-ok"));

        assertTrue(response.getErrorCode().isEmpty());
        assertEquals(GenerationTaskStatus.RUNNING, response.getStatus());
        verify(agentRunClient).createRun(eq("7"), anyString(), anyString(), anyString(), nullable(String.class));
        verify(taskMapper).updateRunning(anyString(), eq("RUNNING"), eq("run-9"));
    }

    private static CreateGenerationTaskRequest createRequest(String clientRequestId) {
        return CreateGenerationTaskRequest.newBuilder()
                .setSessionToken("token")
                .setTargetObjectName("obj-a")
                .setClientRequestId(clientRequestId)
                .setSpecJson("{\"instruction\":\"write csv\",\"timeout_seconds\":60}")
                .build();
    }

    private static GenerationTaskEntity runningTask(String id) {
        GenerationTaskEntity task = new GenerationTaskEntity();
        task.setId(id);
        task.setUserId("7");
        task.setStatus(GenerationTaskStateMachine.RUNNING);
        task.setRunId("run-1");
        task.setCreditCharged(GenerationTaskServiceImpl.PRECHARGE_CREDITS);
        task.setCreditSettled(0);
        task.setSpecJson("{\"instruction\":\"write csv\",\"timeout_seconds\":86400}");
        task.setCreatedAt(OffsetDateTime.now(ZoneOffset.UTC));
        return task;
    }
}
