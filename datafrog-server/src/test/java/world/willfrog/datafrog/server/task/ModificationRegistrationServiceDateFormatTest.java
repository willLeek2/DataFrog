package world.willfrog.datafrog.server.task;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import world.willfrog.alphafrogmicro.agent.idl.AgentArtifactMessage;
import world.willfrog.datafrog.server.client.AgentRunClient;
import world.willfrog.datafrog.server.objectdata.domain.AssertionStatus;
import world.willfrog.datafrog.server.objectdata.domain.DataObject;
import world.willfrog.datafrog.server.objectdata.domain.Frequency;
import world.willfrog.datafrog.server.objectdata.domain.GenMethod;
import world.willfrog.datafrog.server.objectdata.domain.SourceType;
import world.willfrog.datafrog.server.objectdata.domain.Visibility;
import world.willfrog.datafrog.server.objectdata.service.ContentStorageService;
import world.willfrog.datafrog.server.objectdata.service.DataObjectRegistryService;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ModificationRegistrationServiceDateFormatTest {

    @TempDir
    Path dataRoot;

    private ContentStorageService store;
    private ModificationTaskMapper taskMapper;
    private AgentRunClient agentRunClient;
    private DataObjectRegistryService registryService;
    private ModificationRegistrationService registrationService;

    @BeforeEach
    void setUp() {
        store = new ContentStorageService(dataRoot.toString(), false);
        taskMapper = mock(ModificationTaskMapper.class);
        agentRunClient = mock(AgentRunClient.class);
        registryService = mock(DataObjectRegistryService.class);
        registrationService = new ModificationRegistrationService(
                taskMapper, agentRunClient, registryService, store);
    }

    @Test
    void registersEpochMillisProductCsvWithNormalizedCoverageDates() {
        byte[] csv = """
                ts_code,trade_date,close,amount
                000300.SH,1780243200000,4844.2556,1780243200000
                000300.SH,1782230400000,4943.0197,1782230400000
                """.getBytes(StandardCharsets.UTF_8);
        stubSucceededTask("mt_millis", csv);

        registrationService.registerOutcome("mt_millis");

        verify(registryService).newVersionFromBase(
                eq("ds_base"), eq(1), eq("v2-note"),
                eq("2026-06-01"), eq("2026-06-24"), eq(csv));
        verify(taskMapper).updateRegisteredVersion("mt_millis", 2);
    }

    @Test
    void registersCompactDateProductCsvWithNormalizedCoverageDates() {
        byte[] csv = """
                ts_code,end_date,revenue
                000001.SZ,20260331,1000
                000001.SZ,20260630,1200
                """.getBytes(StandardCharsets.UTF_8);
        stubSucceededTask("mt_compact", csv);

        registrationService.registerOutcome("mt_compact");

        verify(registryService).newVersionFromBase(
                eq("ds_base"), eq(1), eq("v2-note"),
                eq("2026-03-31"), eq("2026-06-30"), eq(csv));
        verify(taskMapper).updateRegisteredVersion("mt_compact", 2);
    }

    @Test
    void rejectsProductCsvWithOnlyNumericLookalikeColumns() {
        byte[] csv = """
                ts_code,amount,vol
                000300.SH,1780243200000,20260601
                """.getBytes(StandardCharsets.UTF_8);
        stubSucceededTask("mt_numeric", csv);

        registrationService.registerOutcome("mt_numeric");

        verify(registryService, never()).newVersionFromBase(anyString(), anyInt(), anyString(), anyString(), anyString(), any());
        verify(taskMapper).updateRegistrationFailed(
                eq("mt_numeric"),
                eq(ModificationRegistrationService.ERR_PRODUCT_INVALID),
                contains("没有日期样列"));
    }

    private void stubSucceededTask(String taskId, byte[] csv) {
        ModificationTaskEntity task = new ModificationTaskEntity();
        task.setId(taskId);
        task.setUserId("7");
        task.setRunId("run-1");
        task.setBaseObjectId("ds_base");
        task.setBaseVersion(1);
        task.setVersionNote("v2-note");
        task.setStatus(ModificationTaskStateMachine.SUCCEEDED);

        AgentArtifactMessage artifact = AgentArtifactMessage.newBuilder()
                .setArtifactId("art-1")
                .setType(ModificationRegistrationService.ARTIFACT_TYPE_RUN_OUTPUT)
                .setName("result.csv")
                .setContentType("text/csv")
                .build();

        when(taskMapper.findById(taskId)).thenReturn(task);
        when(agentRunClient.listRunArtifacts("7", "run-1")).thenReturn(List.of(artifact));
        when(agentRunClient.downloadArtifact("7", "art-1")).thenReturn(csv);
        when(taskMapper.updateRegisteredVersion(taskId, 2)).thenReturn(1);
        when(registryService.newVersionFromBase(anyString(), anyInt(), anyString(), anyString(), anyString(), any()))
                .thenReturn(new DataObjectRegistryService.CardView(
                        new DataObject("ds_base", "base", "desc", SourceType.USER, "7", Visibility.PRIVATE,
                                List.of(), "通用表格", Frequency.DAILY, GenMethod.AGENT, "", List.of(),
                                List.of("ts_code"), List.of(), null, null, 2, "csv", "none", "ACTIVE",
                                0L, 0L, null, null),
                        2L, "2026-06-01", "2026-06-24", "checksum", AssertionStatus.NO_ASSERTIONS));
    }
}
