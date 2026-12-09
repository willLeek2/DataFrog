package world.willfrog.datafrog.server.task;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunStatusMessage;
import world.willfrog.datafrog.server.client.AgentRunClient;
import world.willfrog.datafrog.server.client.AuthValidationClient;
import world.willfrog.datafrog.server.client.CreditClient;
import world.willfrog.datafrog.server.httpapi.VisibilityGuard;
import world.willfrog.datafrog.server.objectdata.domain.AssertionStatus;
import world.willfrog.datafrog.server.objectdata.domain.DataObject;
import world.willfrog.datafrog.server.objectdata.service.DataObjectRegistryService;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ModificationTaskCreditFlowTest {

    private AuthValidationClient authValidationClient;
    private CreditClient creditClient;
    private AgentRunClient agentRunClient;
    private ModificationTaskMapper taskMapper;
    private DataObjectRegistryService registryService;
    private VisibilityGuard visibilityGuard;
    private ModificationRegistrationService registrationService;
    private ModificationTaskServiceImpl service;

    @BeforeEach
    void setUp() {
        authValidationClient = mock(AuthValidationClient.class);
        creditClient = mock(CreditClient.class);
        agentRunClient = mock(AgentRunClient.class);
        taskMapper = mock(ModificationTaskMapper.class);
        registryService = mock(DataObjectRegistryService.class);
        visibilityGuard = mock(VisibilityGuard.class);
        registrationService = mock(ModificationRegistrationService.class);
        TaskCreditSupport taskCreditSupport =
                new TaskCreditSupport(authValidationClient, creditClient, agentRunClient);
        service = new ModificationTaskServiceImpl(
                taskCreditSupport, creditClient, agentRunClient, taskMapper,
                registryService, visibilityGuard, registrationService);
        when(authValidationClient.validate(anyString()))
                .thenReturn(AuthValidationClient.AuthValidationResult.valid("7"));
        when(creditClient.getRemainingCredits("7")).thenReturn(100);
        when(taskMapper.findByClientRequestId(eq("7"), anyString())).thenReturn(null);
        when(taskMapper.insert(any())).thenReturn(1);
        when(taskMapper.updateTerminal(any())).thenReturn(1);
        DataObject object = mock(DataObject.class);
        when(object.owner()).thenReturn("7");
        when(object.currentVersion()).thenReturn(1);
        when(registryService.get("obj-1")).thenReturn(
                new DataObjectRegistryService.CardView(object, 0L, "", "", "", AssertionStatus.NO_ASSERTIONS));
        when(visibilityGuard.isVisible("7", "7")).thenReturn(true);
    }

    @Test
    void authValidationTimeoutDoesNotInsertTask() {
        when(authValidationClient.validate(anyString())).thenThrow(new RuntimeException("no response"));

        ModificationTaskServiceImpl.CreateModificationTaskResponse response =
                service.createModificationTask(createRequest("req-1"));

        assertEquals("AUTH_VALIDATION_UNAVAILABLE", response.errorCode());
        verify(taskMapper, never()).insert(any());
        verify(agentRunClient, never()).createRun(
                anyString(), anyString(), anyString(), anyString(), nullable(String.class), eq(true));
    }

    @Test
    void debitTimeoutMarksFailedAndDoesNotLaunch() {
        when(creditClient.debit(eq("7"), eq(ModificationTaskServiceImpl.PRECHARGE_CREDITS), anyString()))
                .thenThrow(new RuntimeException("no response"));

        ModificationTaskServiceImpl.CreateModificationTaskResponse response =
                service.createModificationTask(createRequest("req-2"));

        ArgumentCaptor<ModificationTaskEntity> terminal = ArgumentCaptor.forClass(ModificationTaskEntity.class);
        verify(taskMapper).updateTerminal(terminal.capture());
        assertEquals("FAILED", terminal.getValue().getStatus());
        assertEquals("CREDIT_DEBIT_TIMEOUT", terminal.getValue().getErrorCode());
        assertEquals(0, terminal.getValue().getCreditSettled());
        assertEquals("CREDIT_DEBIT_TIMEOUT", response.errorCode());
        verify(agentRunClient, never()).createRun(
                anyString(), anyString(), anyString(), anyString(), nullable(String.class), eq(true));
        verify(taskMapper, never()).updateCreditSettled(anyString(), anyInt());
    }

    @Test
    void debitNonOkMarksFailedWithRemoteCodeAndDoesNotLaunch() {
        when(creditClient.debit(eq("7"), eq(ModificationTaskServiceImpl.PRECHARGE_CREDITS), anyString()))
                .thenReturn(CreditClient.CreditChangeResult.fail(
                        CreditClient.CreditChangeResult.IDEMPOTENCY_CONFLICT, "防重复编号与已成功的记录不一致", 90));

        ModificationTaskServiceImpl.CreateModificationTaskResponse response =
                service.createModificationTask(createRequest("req-3"));

        ArgumentCaptor<ModificationTaskEntity> terminal = ArgumentCaptor.forClass(ModificationTaskEntity.class);
        verify(taskMapper).updateTerminal(terminal.capture());
        assertEquals("FAILED", terminal.getValue().getStatus());
        assertEquals("IDEMPOTENCY_CONFLICT", terminal.getValue().getErrorCode());
        assertEquals(0, terminal.getValue().getCreditSettled());
        assertEquals("IDEMPOTENCY_CONFLICT", response.errorCode());
        verify(taskMapper, never()).updateCreditSettled(anyString(), anyInt());
    }

    @Test
    void settleOkWritesCreditSettledAfterTerminal() {
        ModificationTaskEntity running = runningTask("mod-ok");
        when(taskMapper.findById("mod-ok")).thenReturn(running);
        when(agentRunClient.getRunStatus("7", "run-1")).thenReturn(
                AgentRunStatusMessage.newBuilder().setId("run-1").setStatus("COMPLETED")
                        .setTotalCreditsConsumed(10).build());
        when(creditClient.settle(eq("7"), eq(25), eq(15), eq("mod-ok")))
                .thenReturn(CreditClient.CreditChangeResult.ok(85));
        when(taskMapper.updateTerminal(any())).thenAnswer(invocation -> {
            ModificationTaskEntity entity = invocation.getArgument(0);
            assertEquals("SUCCEEDED", entity.getStatus());
            assertEquals(0, entity.getCreditSettled());
            return 1;
        });

        service.getModificationTask(new ModificationTaskServiceImpl.GetModificationTaskRequest("token", "mod-ok"));

        verify(taskMapper).updateCreditSettled("mod-ok", 15);
        verify(registrationService).registerOutcome("mod-ok");
    }

    @Test
    void settleNonOkKeepsRunTerminalAndCreditSettledAtZero() {
        ModificationTaskEntity running = runningTask("mod-fail");
        when(taskMapper.findById("mod-fail")).thenReturn(running);
        when(agentRunClient.getRunStatus("7", "run-1")).thenReturn(
                AgentRunStatusMessage.newBuilder().setId("run-1").setStatus("COMPLETED")
                        .setTotalCreditsConsumed(10).build());
        when(creditClient.settle(eq("7"), eq(25), eq(15), eq("mod-fail")))
                .thenReturn(CreditClient.CreditChangeResult.fail(
                        CreditClient.CreditChangeResult.INVALID_ARGUMENT, "参数不合法", 70));

        service.getModificationTask(new ModificationTaskServiceImpl.GetModificationTaskRequest("token", "mod-fail"));

        verify(taskMapper).updateTerminal(any());
        verify(taskMapper, never()).updateCreditSettled(anyString(), anyInt());
        verify(registrationService).registerOutcome("mod-fail");
    }

    private static ModificationTaskServiceImpl.CreateModificationTaskRequest createRequest(String clientRequestId) {
        return new ModificationTaskServiceImpl.CreateModificationTaskRequest(
                "token",
                "{\"instruction\":\"edit csv\",\"timeout_seconds\":60,"
                        + "\"base_object_id\":\"obj-1\",\"version_note\":\"fix\"}",
                clientRequestId);
    }

    private static ModificationTaskEntity runningTask(String id) {
        ModificationTaskEntity task = new ModificationTaskEntity();
        task.setId(id);
        task.setUserId("7");
        task.setStatus(ModificationTaskStateMachine.RUNNING);
        task.setRunId("run-1");
        task.setCreditCharged(ModificationTaskServiceImpl.PRECHARGE_CREDITS);
        task.setCreditSettled(0);
        task.setSpecJson("{\"instruction\":\"edit csv\",\"timeout_seconds\":86400,"
                + "\"base_object_id\":\"obj-1\",\"version_note\":\"fix\"}");
        task.setCreatedAt(OffsetDateTime.now(ZoneOffset.UTC));
        return task;
    }
}
