package world.willfrog.datafrog.server.task;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import world.willfrog.alphafrogmicro.agent.idl.AgentArtifactMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunStatusMessage;
import world.willfrog.datafrog.idl.GetGenerationTaskRequest;
import world.willfrog.datafrog.server.client.AgentRunClient;
import world.willfrog.datafrog.server.client.AuthValidationClient;
import world.willfrog.datafrog.server.client.CreditClient;
import world.willfrog.datafrog.server.objectdata.domain.AssertionStatus;
import world.willfrog.datafrog.server.objectdata.domain.DataObject;
import world.willfrog.datafrog.server.objectdata.domain.Frequency;
import world.willfrog.datafrog.server.objectdata.domain.GenMethod;
import world.willfrog.datafrog.server.objectdata.domain.SourceType;
import world.willfrog.datafrog.server.objectdata.domain.Visibility;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectMapper;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectRow;
import world.willfrog.datafrog.server.objectdata.service.DataObjectRegistryService;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GenerationTaskReviewTest {

    private static final byte[] VALID_CSV = "trade_date,value\n2020-01-02,1\n".getBytes(StandardCharsets.UTF_8);
    private static final String SPEC_JSON = "{"
            + "\"instruction\":\"write csv\","
            + "\"timeout_seconds\":86400,"
            + "\"description\":\"daily bars\","
            + "\"coverage_scope\":\"cn-equity\","
            + "\"frequency\":\"daily\","
            + "\"primary_key\":[\"trade_date\"],"
            + "\"semantic_refs\":[{\"name\":\"sharpe_ratio\",\"version\":1}]"
            + "}";

    private AuthValidationClient authValidationClient;
    private CreditClient creditClient;
    private AgentRunClient agentRunClient;
    private GenerationTaskMapper taskMapper;
    private GenerationProductStore productStore;
    private DataObjectRegistryService registryService;
    private DataObjectMapper dataObjectMapper;
    private GenerationTaskServiceImpl service;

    @BeforeEach
    void setUp() {
        authValidationClient = mock(AuthValidationClient.class);
        creditClient = mock(CreditClient.class);
        agentRunClient = mock(AgentRunClient.class);
        taskMapper = mock(GenerationTaskMapper.class);
        productStore = mock(GenerationProductStore.class);
        registryService = mock(DataObjectRegistryService.class);
        dataObjectMapper = mock(DataObjectMapper.class);
        service = new GenerationTaskServiceImpl(
                authValidationClient, creditClient, agentRunClient, taskMapper,
                new ProductionResultValidator(), productStore, registryService, dataObjectMapper);
        when(dataObjectMapper.listByGenTask(anyString())).thenReturn(List.of());
        when(authValidationClient.validate(anyString()))
                .thenReturn(AuthValidationClient.AuthValidationResult.valid("7"));
        when(taskMapper.updateTerminal(any())).thenReturn(1);
        when(creditClient.settle(anyString(), eq(25), eq(15), anyString()))
                .thenReturn(CreditClient.CreditChangeResult.ok(85));
        when(agentRunClient.getRunStatus("7", "run-1")).thenReturn(
                AgentRunStatusMessage.newBuilder().setId("run-1").setStatus("COMPLETED")
                        .setTotalCreditsConsumed(10).build());
        when(agentRunClient.listRunArtifacts("7", "run-1")).thenReturn(List.of(
                AgentArtifactMessage.newBuilder()
                        .setArtifactId("art-1")
                        .setType("run_output")
                        .setName("result.csv")
                        .setContentType("text/csv")
                        .build()));
        when(agentRunClient.downloadArtifact("7", "art-1")).thenReturn(VALID_CSV);
    }

    @Test
    void completedRunStoresValidatedProductAndDoesNotRegisterUntilApprove() {
        GenerationTaskEntity running = runningTask("task-ok");
        when(taskMapper.findById("task-ok")).thenReturn(running);

        service.getGenerationTask(GetGenerationTaskRequest.newBuilder()
                .setSessionToken("token").setTaskId("task-ok").build());

        ArgumentCaptor<GenerationTaskEntity> terminal = ArgumentCaptor.forClass(GenerationTaskEntity.class);
        verify(taskMapper).updateTerminal(terminal.capture());
        assertEquals("SUCCEEDED", terminal.getValue().getStatus());
        assertEquals(Boolean.FALSE, terminal.getValue().getIncomplete());
        verify(productStore).put("task-ok", "1", VALID_CSV, true);
        verify(registryService, never()).register(any());
    }

    @Test
    void invalidProductMarksIncompleteAndIsNotReadyToRegister() {
        when(agentRunClient.downloadArtifact("7", "art-1"))
                .thenReturn("timestamp_ms,value\n1,2\n".getBytes(StandardCharsets.UTF_8));
        GenerationTaskEntity running = runningTask("task-bad");
        when(taskMapper.findById("task-bad")).thenReturn(running);

        service.getGenerationTask(GetGenerationTaskRequest.newBuilder()
                .setSessionToken("token").setTaskId("task-bad").build());

        ArgumentCaptor<GenerationTaskEntity> terminal = ArgumentCaptor.forClass(GenerationTaskEntity.class);
        verify(taskMapper).updateTerminal(terminal.capture());
        assertEquals("FAILED", terminal.getValue().getStatus());
        assertEquals(Boolean.TRUE, terminal.getValue().getIncomplete());
        verify(productStore).put(eq("task-bad"), eq("1"), any(), eq(false));
        verify(registryService, never()).register(any());
    }

    @Test
    void approveRegistersConcatenatedValidatedCsv() {
        GenerationTaskEntity succeeded = terminalTask("task-ok", GenerationTaskStateMachine.SUCCEEDED, false);
        when(taskMapper.findById("task-ok")).thenReturn(succeeded);
        GenerationProductEntity row = new GenerationProductEntity();
        row.setTaskId("task-ok");
        row.setShardId("1");
        row.setValidated(true);
        when(productStore.listValidated("task-ok")).thenReturn(List.of(row));
        when(productStore.concatValidatedCsv("task-ok")).thenReturn(VALID_CSV);
        when(registryService.register(any())).thenReturn(card("ds_ok"));

        GenerationTaskServiceImpl.ReviewGenerationTaskResponse response =
                service.reviewGenerationTask("task-ok", "APPROVE");

        assertEquals("APPROVE", response.decision());
        assertEquals("ds_ok", response.objectId());
        assertEquals("SUCCEEDED", response.status());
        assertTrue(response.errorCode().isEmpty());
        ArgumentCaptor<DataObjectRegistryService.RegisterCommand> cmd =
                ArgumentCaptor.forClass(DataObjectRegistryService.RegisterCommand.class);
        verify(registryService).register(cmd.capture());
        assertEquals("obj-a", cmd.getValue().name());
        assertEquals("7", cmd.getValue().owner());
        assertEquals("private", cmd.getValue().visibility());
        assertEquals("agent", cmd.getValue().genMethod());
        assertEquals("task-ok", cmd.getValue().genTask());
        assertEquals("daily bars", cmd.getValue().description());
        assertEquals("2020-01-02", cmd.getValue().coverageStart());
        assertEquals("2020-01-02", cmd.getValue().coverageEnd());
    }

    @Test
    void secondApproveReturnsSameObjectIdWithoutRegisteringAgain() {
        GenerationTaskEntity succeeded = terminalTask("task-ok", GenerationTaskStateMachine.SUCCEEDED, false);
        when(taskMapper.findById("task-ok")).thenReturn(succeeded);
        GenerationProductEntity row = new GenerationProductEntity();
        row.setTaskId("task-ok");
        row.setShardId("1");
        row.setValidated(true);
        when(productStore.listValidated("task-ok")).thenReturn(List.of(row));
        when(productStore.concatValidatedCsv("task-ok")).thenReturn(VALID_CSV);
        when(registryService.register(any())).thenReturn(card("ds_ok"));
        when(dataObjectMapper.listByGenTask("task-ok"))
                .thenReturn(List.of())
                .thenReturn(List.of(objectRow("ds_ok")));

        GenerationTaskServiceImpl.ReviewGenerationTaskResponse first =
                service.reviewGenerationTask("task-ok", "APPROVE");
        GenerationTaskServiceImpl.ReviewGenerationTaskResponse second =
                service.reviewGenerationTask("task-ok", "APPROVE");

        assertEquals("ds_ok", first.objectId());
        assertEquals("ds_ok", second.objectId());
        assertEquals("APPROVE", second.decision());
        assertTrue(second.errorCode().isEmpty());
        verify(registryService, times(1)).register(any());
    }

    @Test
    void approveThenRejectReturnsSameRegisteredObjectId() {
        GenerationTaskEntity succeeded = terminalTask("task-ok", GenerationTaskStateMachine.SUCCEEDED, false);
        when(taskMapper.findById("task-ok")).thenReturn(succeeded);
        GenerationProductEntity row = new GenerationProductEntity();
        row.setTaskId("task-ok");
        row.setShardId("1");
        row.setValidated(true);
        when(productStore.listValidated("task-ok")).thenReturn(List.of(row));
        when(productStore.concatValidatedCsv("task-ok")).thenReturn(VALID_CSV);
        when(registryService.register(any())).thenReturn(card("ds_ok"));
        when(dataObjectMapper.listByGenTask("task-ok"))
                .thenReturn(List.of())
                .thenReturn(List.of(objectRow("ds_ok")));

        GenerationTaskServiceImpl.ReviewGenerationTaskResponse approve =
                service.reviewGenerationTask("task-ok", "APPROVE");
        GenerationTaskServiceImpl.ReviewGenerationTaskResponse reject =
                service.reviewGenerationTask("task-ok", "REJECT");

        assertEquals("ds_ok", approve.objectId());
        assertEquals("ds_ok", reject.objectId());
        assertEquals("REJECT", reject.decision());
        assertTrue(reject.errorCode().isEmpty());
        verify(registryService, times(1)).register(any());
    }

    @Test
    void rejectThenApproveStillRegistersOnce() {
        GenerationTaskEntity succeeded = terminalTask("task-ok", GenerationTaskStateMachine.SUCCEEDED, false);
        when(taskMapper.findById("task-ok")).thenReturn(succeeded);
        GenerationProductEntity row = new GenerationProductEntity();
        row.setTaskId("task-ok");
        row.setShardId("1");
        row.setValidated(true);
        when(productStore.listValidated("task-ok")).thenReturn(List.of(row));
        when(productStore.concatValidatedCsv("task-ok")).thenReturn(VALID_CSV);
        when(registryService.register(any())).thenReturn(card("ds_ok"));
        when(dataObjectMapper.listByGenTask("task-ok")).thenReturn(List.of());

        GenerationTaskServiceImpl.ReviewGenerationTaskResponse reject =
                service.reviewGenerationTask("task-ok", "REJECT");
        GenerationTaskServiceImpl.ReviewGenerationTaskResponse approve =
                service.reviewGenerationTask("task-ok", "APPROVE");

        assertTrue(reject.objectId().isEmpty());
        assertEquals("REJECT", reject.decision());
        assertEquals("ds_ok", approve.objectId());
        assertEquals("APPROVE", approve.decision());
        verify(registryService, times(1)).register(any());
    }

    @Test
    void rejectKeepsTerminalStatusAndDoesNotRegister() {
        GenerationTaskEntity succeeded = terminalTask("task-ok", GenerationTaskStateMachine.SUCCEEDED, false);
        when(taskMapper.findById("task-ok")).thenReturn(succeeded);

        GenerationTaskServiceImpl.ReviewGenerationTaskResponse response =
                service.reviewGenerationTask("task-ok", "REJECT");

        assertEquals("REJECT", response.decision());
        assertEquals("SUCCEEDED", response.status());
        assertTrue(response.errorCode().isEmpty());
        verify(registryService, never()).register(any());
        verify(productStore, never()).concatValidatedCsv(anyString());
    }

    @Test
    void approveAfterOwnerDeletedObjectReturnsFirstObjectId() {
        GenerationTaskEntity succeeded = terminalTask("task-ok", GenerationTaskStateMachine.SUCCEEDED, false);
        when(taskMapper.findById("task-ok")).thenReturn(succeeded);
        when(dataObjectMapper.listByGenTask("task-ok")).thenReturn(List.of(objectRow("ds_ok", "DELETED")));

        GenerationTaskServiceImpl.ReviewGenerationTaskResponse response =
                service.reviewGenerationTask("task-ok", "APPROVE");

        assertEquals("ds_ok", response.objectId());
        assertEquals("APPROVE", response.decision());
        verify(registryService, never()).register(any());
    }

    @Test
    void concurrentApproveUniqueConflictReturnsExistingObject() {
        GenerationTaskEntity succeeded = terminalTask("task-ok", GenerationTaskStateMachine.SUCCEEDED, false);
        when(taskMapper.findById("task-ok")).thenReturn(succeeded);
        GenerationProductEntity row = new GenerationProductEntity();
        row.setTaskId("task-ok");
        row.setShardId("1");
        row.setValidated(true);
        when(productStore.listValidated("task-ok")).thenReturn(List.of(row));
        when(productStore.concatValidatedCsv("task-ok")).thenReturn(VALID_CSV);
        when(registryService.register(any())).thenThrow(new DuplicateKeyException("idx_df_data_object_gen_task_unique"));
        when(dataObjectMapper.listByGenTask("task-ok"))
                .thenReturn(List.of())
                .thenReturn(List.of(objectRow("ds_ok")));

        GenerationTaskServiceImpl.ReviewGenerationTaskResponse response =
                service.reviewGenerationTask("task-ok", "APPROVE");

        assertEquals("ds_ok", response.objectId());
        assertEquals("APPROVE", response.decision());
        assertTrue(response.errorCode().isEmpty());
    }

    private static GenerationTaskEntity runningTask(String id) {
        GenerationTaskEntity task = terminalTask(id, GenerationTaskStateMachine.RUNNING, false);
        task.setFinishedAt(null);
        return task;
    }

    private static GenerationTaskEntity terminalTask(String id, String status, boolean incomplete) {
        GenerationTaskEntity task = new GenerationTaskEntity();
        task.setId(id);
        task.setUserId("7");
        task.setTargetObjectName("obj-a");
        task.setStatus(status);
        task.setRunId("run-1");
        task.setIncomplete(incomplete);
        task.setCreditCharged(GenerationTaskServiceImpl.PRECHARGE_CREDITS);
        task.setCreditSettled(0);
        task.setSpecJson(SPEC_JSON);
        task.setCreatedAt(OffsetDateTime.now(ZoneOffset.UTC));
        if (!GenerationTaskStateMachine.RUNNING.equals(status)) {
            task.setFinishedAt(OffsetDateTime.now(ZoneOffset.UTC));
        }
        return task;
    }

    private static DataObjectRow objectRow(String objectId) {
        return objectRow(objectId, "ACTIVE");
    }

    private static DataObjectRow objectRow(String objectId, String status) {
        return new DataObjectRow(
                objectId, "obj-a", "daily bars", "user", "7", "private",
                "[]", "cn-equity", "daily", "agent", "task-ok",
                "[]", "[\"trade_date\"]", "[]", null, null, 1, "csv", "none", status,
                0L, 0L, null, null, null);
    }

    private static DataObjectRegistryService.CardView card(String objectId) {
        DataObject object = new DataObject(
                objectId, "obj-a", "daily bars", SourceType.USER, "7", Visibility.PRIVATE,
                List.of(), "cn-equity", Frequency.DAILY, GenMethod.AGENT, "", List.of(),
                List.of("trade_date"), List.of(), null, null, 1, "csv", "none", "ACTIVE",
                0L, 0L, null, null);
        return new DataObjectRegistryService.CardView(
                object, 1L, "2020-01-02", "2020-01-02", "checksum", AssertionStatus.NO_ASSERTIONS);
    }
}
