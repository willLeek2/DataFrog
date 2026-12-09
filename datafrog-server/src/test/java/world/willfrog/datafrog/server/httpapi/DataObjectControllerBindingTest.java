package world.willfrog.datafrog.server.httpapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import world.willfrog.datafrog.idl.DataObjectCard;
import world.willfrog.datafrog.idl.GetDataObjectResponse;
import world.willfrog.datafrog.idl.ListDataObjectsResponse;
import world.willfrog.datafrog.idl.ResultInfo;
import world.willfrog.datafrog.idl.SourceType;
import world.willfrog.datafrog.idl.Visibility;
import world.willfrog.datafrog.server.maintenance.ExportRateLimiter;
import world.willfrog.datafrog.server.maintenance.MaintenanceAccessGuard;
import world.willfrog.datafrog.server.objectdata.service.ArchiveFillService;
import world.willfrog.datafrog.server.objectdata.service.DataObjectRegistryService;
import world.willfrog.datafrog.server.rpc.DataObjectServiceImpl;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DataObjectControllerBindingTest {

    private static final String USER_ID = "user-1";
    private static final String PREFIX = SessionAuthFilter.API_PREFIX;

    private DataObjectServiceImpl dataObjectService;
    private DataObjectRegistryService registry;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        dataObjectService = mock(DataObjectServiceImpl.class);
        registry = mock(DataObjectRegistryService.class);
        DataObjectController controller = new DataObjectController(
                dataObjectService,
                registry,
                new VisibilityGuard(),
                new ErrorMapping(),
                mock(ExportFileSupport.class),
                mock(ExportRateLimiter.class),
                new ObjectMapper(),
                mock(MaintenanceAccessGuard.class),
                mock(ArchiveFillService.class));
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler(new ProblemResponses(new ObjectMapper())))
                .build();
    }

    @Test
    void invalidLimitTypeReturns400() throws Exception {
        mockMvc.perform(get(PREFIX + "/data-objects")
                        .requestAttr(AuthContext.USER_ID_ATTRIBUTE, USER_ID)
                        .param("limit", "not-a-number"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void invalidOffsetReturns400() throws Exception {
        mockMvc.perform(get(PREFIX + "/data-objects")
                        .requestAttr(AuthContext.USER_ID_ATTRIBUTE, USER_ID)
                        .param("offset", "abc"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void filterOwnerPresentReturns400() throws Exception {
        mockMvc.perform(get(PREFIX + "/data-objects")
                        .requestAttr(AuthContext.USER_ID_ATTRIBUTE, USER_ID)
                        .param("filter_owner", "someone-else"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void listBindsAndReturnsItemsAndTotal() throws Exception {
        when(dataObjectService.listDataObjects(any())).thenReturn(
                ListDataObjectsResponse.newBuilder()
                        .setResult(ResultInfo.newBuilder().setOk(true).build())
                        .build());
        when(registry.list(any(), isNull(), eq(1), eq(0)))
                .thenReturn(new DataObjectRegistryService.ListPage(List.of(), 0));

        mockMvc.perform(get(PREFIX + "/data-objects")
                        .requestAttr(AuthContext.USER_ID_ATTRIBUTE, USER_ID)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0))
                .andExpect(jsonPath("$.items").isArray());
    }

    @Test
    void getBindsPathVariableAndReturnsCard() throws Exception {
        DataObjectCard card = DataObjectCard.newBuilder()
                .setId("ds_1")
                .setOwner(USER_ID)
                .setVisibility(Visibility.PRIVATE)
                .setSourceType(SourceType.USER)
                .build();
        when(dataObjectService.getDataObject(any())).thenReturn(
                GetDataObjectResponse.newBuilder()
                        .setResult(ResultInfo.newBuilder().setOk(true).build())
                        .setCard(card)
                        .build());

        mockMvc.perform(get(PREFIX + "/data-objects/{objectId}", "ds_1")
                        .requestAttr(AuthContext.USER_ID_ATTRIBUTE, USER_ID)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("ds_1"))
                .andExpect(jsonPath("$.owner").value(USER_ID));
    }
}
