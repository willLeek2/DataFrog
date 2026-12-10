package world.willfrog.datafrog.server.rpc;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import world.willfrog.datafrog.idl.ErrorCode;
import world.willfrog.datafrog.idl.Frequency;
import world.willfrog.datafrog.idl.GenMethod;
import world.willfrog.datafrog.idl.RegisterDataObjectRequest;
import world.willfrog.datafrog.idl.RegisterDataObjectResponse;
import world.willfrog.datafrog.idl.SourceType;
import world.willfrog.datafrog.idl.Visibility;
import world.willfrog.datafrog.server.objectdata.domain.AssertionStatus;
import world.willfrog.datafrog.server.objectdata.domain.DataObject;
import world.willfrog.datafrog.server.objectdata.service.ArchiveFillService;
import world.willfrog.datafrog.server.objectdata.service.ContentStorageService;
import world.willfrog.datafrog.server.objectdata.service.ConventionValidator;
import world.willfrog.datafrog.server.objectdata.service.DataObjectRegistryService;
import world.willfrog.datafrog.server.objectdata.service.SemanticDefinitionService;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DataObjectServiceRegisterFillTest {

    private static final byte[] TOOL_CSV =
            "trade_date,ts_code,close\n2024-01-01,000001.SZ,10\n2024-01-02,000001.SZ,11\n"
                    .getBytes(StandardCharsets.UTF_8);
    private static final byte[] MILLIS_TOOL_CSV =
            ("ts_code,trade_date,close,amount,vol\n"
                    + "000300.SH,1780243200000,4844.2556,1780243200000,20260601\n"
                    + "000300.SH,1782230400000,4943.0197,1782230400000,20260624\n")
                    .getBytes(StandardCharsets.UTF_8);
    private static final byte[] QUOTED_CSV =
            "\"Last, First\",age\n\"Smith, John\",1\n".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path dataRoot;

    private ContentStorageService store;
    private DataObjectRegistryService registry;
    private DataObjectServiceImpl service;

    @BeforeEach
    void setUp() {
        store = new ContentStorageService(dataRoot.toString(), false);
        registry = mock(DataObjectRegistryService.class);
        service = new DataObjectServiceImpl(registry, mock(SemanticDefinitionService.class),
                new ArchiveFillService(store));
        when(registry.register(any())).thenAnswer(inv -> {
            DataObjectRegistryService.RegisterCommand cmd = inv.getArgument(0);
            new ConventionValidator().validateRegistration(cmd, List.of());
            return card(cmd);
        });
    }

    @Test
    void toolShapedRequestFillsSixFieldsAndRegisters() {
        RegisterDataObjectResponse response = service.registerDataObject(toolRequest(TOOL_CSV));
        assertTrue(response.getResult().getOk());
        ArgumentCaptor<DataObjectRegistryService.RegisterCommand> captor =
                ArgumentCaptor.forClass(DataObjectRegistryService.RegisterCommand.class);
        org.mockito.Mockito.verify(registry).register(captor.capture());
        DataObjectRegistryService.RegisterCommand cmd = captor.getValue();
        assertEquals("generic_table", cmd.semanticRefs().get(0).name());
        assertEquals(1, cmd.semanticRefs().get(0).version());
        assertEquals(List.of("trade_date", "ts_code", "close"), cmd.primaryKey());
        assertEquals("通用表格", cmd.coverageScope());
        assertEquals("2024-01-01", cmd.coverageStart());
        assertEquals("2024-01-02", cmd.coverageEnd());
        assertEquals("daily", cmd.frequency());
        assertEquals("user", cmd.sourceType());
        assertEquals("private", cmd.visibility());
        assertEquals("agent", cmd.genMethod());
    }

    @Test
    void toolShapedEpochMillisCsvDerivesDailyCoverageRange() {
        RegisterDataObjectResponse response = service.registerDataObject(toolRequest(MILLIS_TOOL_CSV));
        assertTrue(response.getResult().getOk());
        ArgumentCaptor<DataObjectRegistryService.RegisterCommand> captor =
                ArgumentCaptor.forClass(DataObjectRegistryService.RegisterCommand.class);
        org.mockito.Mockito.verify(registry).register(captor.capture());
        DataObjectRegistryService.RegisterCommand cmd = captor.getValue();
        assertEquals("generic_table", cmd.semanticRefs().get(0).name());
        assertEquals("2026-06-01", cmd.coverageStart());
        assertEquals("2026-06-24", cmd.coverageEnd());
        assertEquals("daily", cmd.frequency());
    }

    @Test
    void quotedCommaHeaderBecomesOnePrimaryKeyColumn() {
        RegisterDataObjectResponse response = service.registerDataObject(toolRequest(QUOTED_CSV));
        assertTrue(response.getResult().getOk());
        ArgumentCaptor<DataObjectRegistryService.RegisterCommand> captor =
                ArgumentCaptor.forClass(DataObjectRegistryService.RegisterCommand.class);
        org.mockito.Mockito.verify(registry).register(captor.capture());
        assertEquals(List.of("Last, First", "age"), captor.getValue().primaryKey());
    }

    @Test
    void systemSourceStillRequiresExplicitSemanticRefs() {
        RegisterDataObjectRequest request = RegisterDataObjectRequest.newBuilder()
                .setName("系统表")
                .setDescription("受控生产")
                .setOwner("system")
                .setSourceType(SourceType.SYSTEM)
                .setVisibility(Visibility.PUBLIC)
                .setGenMethod(GenMethod.FETCH)
                .setFrequency(Frequency.DAILY)
                .setCoverageScope("cn-equity")
                .setCoverageStart("2024-01-01")
                .setCoverageEnd("2024-01-02")
                .addPrimaryKey("trade_date")
                .setCsvContent(ByteString.copyFrom(TOOL_CSV))
                .build();
        RegisterDataObjectResponse response = service.registerDataObject(request);
        assertFalse(response.getResult().getOk());
        assertEquals(ErrorCode.INVALID_CONVENTION, response.getResult().getCode());
        assertTrue(response.getResult().getMessage().contains("semantic_refs"));
    }

    @Test
    void missingVisibilityStillReturnsConventionViolation() {
        RegisterDataObjectRequest request = RegisterDataObjectRequest.newBuilder()
                .setName("日线")
                .setDescription("归档")
                .setOwner("7")
                .setSourceType(SourceType.USER)
                .setGenMethod(GenMethod.AGENT)
                .setCsvContent(ByteString.copyFrom(TOOL_CSV))
                .build();
        RegisterDataObjectResponse response = service.registerDataObject(request);
        assertFalse(response.getResult().getOk());
        assertEquals(ErrorCode.INVALID_CONVENTION, response.getResult().getCode());
        assertTrue(response.getResult().getMessage().contains("visibility 未声明"));
    }

    private static RegisterDataObjectRequest toolRequest(byte[] csv) {
        return RegisterDataObjectRequest.newBuilder()
                .setName("日线")
                .setDescription("归档")
                .setOwner("7")
                .setSourceType(SourceType.USER)
                .setVisibility(Visibility.PRIVATE)
                .setGenMethod(GenMethod.AGENT)
                .setCsvContent(ByteString.copyFrom(csv))
                .build();
    }

    private static DataObjectRegistryService.CardView card(DataObjectRegistryService.RegisterCommand cmd) {
        DataObject object = new DataObject(
                "ds_tool", cmd.name(), cmd.description(),
                world.willfrog.datafrog.server.objectdata.domain.SourceType.valueOf(cmd.sourceType().toUpperCase()),
                cmd.owner(),
                world.willfrog.datafrog.server.objectdata.domain.Visibility.valueOf(cmd.visibility().toUpperCase()),
                cmd.semanticRefs(),
                cmd.coverageScope(),
                world.willfrog.datafrog.server.objectdata.domain.Frequency.valueOf(cmd.frequency().toUpperCase()),
                world.willfrog.datafrog.server.objectdata.domain.GenMethod.valueOf(cmd.genMethod().toUpperCase()),
                "", List.of(), cmd.primaryKey(), List.of(), null, null, 1, "csv", "none", "ACTIVE",
                0L, 0L, null, null);
        return new DataObjectRegistryService.CardView(
                object, 1L, cmd.coverageStart(), cmd.coverageEnd(), "checksum", AssertionStatus.NO_ASSERTIONS);
    }
}
