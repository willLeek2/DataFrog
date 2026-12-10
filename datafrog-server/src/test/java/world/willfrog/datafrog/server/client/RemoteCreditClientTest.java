package world.willfrog.datafrog.server.client;

import org.apache.dubbo.config.annotation.DubboReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.stereotype.Component;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.alphafrogmicro.agent.idl.AgentCreditChangeResponse;
import world.willfrog.alphafrogmicro.agent.idl.AgentDubboService;
import world.willfrog.alphafrogmicro.agent.idl.DebitCreditsRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentCreditsRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentCreditsResponse;
import world.willfrog.alphafrogmicro.agent.idl.SettleCreditsRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RemoteCreditClientTest {

    private AgentDubboService stub;
    private RemoteCreditClient client;

    @BeforeEach
    void setUp() {
        stub = mock(AgentDubboService.class);
        client = new RemoteCreditClient();
        ReflectionTestUtils.setField(client, "agentDubboService", stub);
    }

    @Test
    void getRemainingCreditsUsesRemainingCreditsField() {
        when(stub.getCredits(any())).thenReturn(
                GetAgentCreditsResponse.newBuilder()
                        .setTotalCredits(100)
                        .setRemainingCredits(42)
                        .setUsedCredits(58)
                        .build());

        assertEquals(42, client.getRemainingCredits("7"));

        ArgumentCaptor<GetAgentCreditsRequest> captor = ArgumentCaptor.forClass(GetAgentCreditsRequest.class);
        verify(stub).getCredits(captor.capture());
        assertEquals("7", captor.getValue().getUserId());
    }

    @Test
    void debitMapsRequestAndSuccessResponse() {
        when(stub.debitCredits(any())).thenReturn(okResponse(60));

        CreditClient.CreditChangeResult result = client.debit("7", 40, "task-1");

        assertOk(result, 60);
        ArgumentCaptor<DebitCreditsRequest> captor = ArgumentCaptor.forClass(DebitCreditsRequest.class);
        verify(stub).debitCredits(captor.capture());
        assertEquals("7", captor.getValue().getUserId());
        assertEquals(40, captor.getValue().getAmount());
        assertEquals("task-1", captor.getValue().getIdempotencyKey());
    }

    @Test
    void settleMapsRequestAndSuccessResponse() {
        when(stub.settleCredits(any())).thenReturn(okResponse(75));

        CreditClient.CreditChangeResult result = client.settle("7", 40, 25, "task-1");

        assertOk(result, 75);
        ArgumentCaptor<SettleCreditsRequest> captor = ArgumentCaptor.forClass(SettleCreditsRequest.class);
        verify(stub).settleCredits(captor.capture());
        assertEquals("7", captor.getValue().getUserId());
        assertEquals(40, captor.getValue().getChargedAmount());
        assertEquals(25, captor.getValue().getSettledAmount());
        assertEquals("task-1", captor.getValue().getIdempotencyKey());
    }

    @Test
    void failureResponsesMapErrorCodeMessageAndRemaining() {
        when(stub.debitCredits(any())).thenReturn(failResponse(
                CreditClient.CreditChangeResult.INSUFFICIENT_CREDITS, "余额不足", 3));
        CreditClient.CreditChangeResult insufficient = client.debit("7", 10, "k");
        assertFail(insufficient, CreditClient.CreditChangeResult.INSUFFICIENT_CREDITS, "余额不足", 3);

        when(stub.debitCredits(any())).thenReturn(failResponse(
                CreditClient.CreditChangeResult.INVALID_ARGUMENT, "参数不合法", 20));
        assertFail(client.debit("", 10, "k"),
                CreditClient.CreditChangeResult.INVALID_ARGUMENT, "参数不合法", 20);

        when(stub.debitCredits(any())).thenReturn(failResponse(
                CreditClient.CreditChangeResult.USER_NOT_FOUND, "没有这个用户", 0));
        assertFail(client.debit("8", 10, "k"),
                CreditClient.CreditChangeResult.USER_NOT_FOUND, "没有这个用户", 0);

        when(stub.settleCredits(any())).thenReturn(failResponse(
                CreditClient.CreditChangeResult.IDEMPOTENCY_CONFLICT, "防重复编号与已成功的记录不一致", 90));
        assertFail(client.settle("7", 10, 5, "k"),
                CreditClient.CreditChangeResult.IDEMPOTENCY_CONFLICT, "防重复编号与已成功的记录不一致", 90);
    }

    @Test
    void nullFieldsAreSentAsEmptyStringsNeverNull() {
        when(stub.debitCredits(any())).thenReturn(failResponse(
                CreditClient.CreditChangeResult.INVALID_ARGUMENT, "参数不合法", 0));

        CreditClient.CreditChangeResult result = client.debit(null, 1, null);
        assertEquals(CreditClient.CreditChangeResult.INVALID_ARGUMENT, result.getErrorCode());
        assertNotNull(result.getMessage());
        assertNotNull(result.getErrorCode());

        ArgumentCaptor<DebitCreditsRequest> captor = ArgumentCaptor.forClass(DebitCreditsRequest.class);
        verify(stub).debitCredits(captor.capture());
        assertEquals("", captor.getValue().getUserId());
        assertEquals("", captor.getValue().getIdempotencyKey());
        assertNotNull(captor.getValue().getUserId());
        assertNotNull(captor.getValue().getIdempotencyKey());
    }

    @Test
    void productionBeanIsRemoteAndLocalIsNotAComponent() {
        assertNotNull(RemoteCreditClient.class.getAnnotation(Component.class));
        assertNull(LocalCreditClient.class.getAnnotation(Component.class));
    }

    @Test
    void dubboReferenceUsesLangchainGroupAndStartupCheckOff() throws Exception {
        DubboReference ref = RemoteCreditClient.class
                .getDeclaredField("agentDubboService")
                .getAnnotation(DubboReference.class);
        assertEquals("langchain", ref.group());
        assertFalse(ref.check());
        assertEquals(8000, ref.timeout());
        assertEquals(1, ref.retries());
        assertEquals("", ref.tag());
        assertEquals(0, ref.methods().length);
    }

    private static AgentCreditChangeResponse okResponse(int remaining) {
        return AgentCreditChangeResponse.newBuilder()
                .setSuccess(true)
                .setErrorCode(CreditClient.CreditChangeResult.OK)
                .setMessage("")
                .setRemainingCredits(remaining)
                .build();
    }

    private static AgentCreditChangeResponse failResponse(String code, String message, int remaining) {
        return AgentCreditChangeResponse.newBuilder()
                .setSuccess(false)
                .setErrorCode(code)
                .setMessage(message)
                .setRemainingCredits(remaining)
                .build();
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
