package world.willfrog.datafrog.server.client;

import org.apache.dubbo.config.annotation.DubboReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.stereotype.Component;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.alphafrogmicro.frontend.idl.FrontendSessionService;
import world.willfrog.alphafrogmicro.frontend.idl.ValidateUserSessionRequest;
import world.willfrog.alphafrogmicro.frontend.idl.ValidateUserSessionResponse;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RemoteAuthValidationClientTest {

    private FrontendSessionService stub;
    private RemoteAuthValidationClient client;

    @BeforeEach
    void setUp() {
        stub = mock(FrontendSessionService.class);
        client = new RemoteAuthValidationClient();
        ReflectionTestUtils.setField(client, "frontendSessionService", stub);
    }

    @Test
    void successMapsValidUserIdAndEmptyMessage() {
        when(stub.validateUserSession(any())).thenReturn(
                ValidateUserSessionResponse.newBuilder()
                        .setValid(true)
                        .setUserId("42")
                        .setMessage("")
                        .build());

        AuthValidationClient.AuthValidationResult result = client.validate("token");

        assertTrue(result.isValid());
        assertEquals("42", result.getUserId());
        assertEquals("", result.getMessage());
        assertNotNull(result.getMessage());
    }

    @Test
    void failureMessagesMapToInvalidResultWithEmptyUserId() {
        for (String message : List.of("登录凭证为空", "登录凭证无效或已过期", "登录已结束", "账号已停用")) {
            when(stub.validateUserSession(any())).thenReturn(
                    ValidateUserSessionResponse.newBuilder()
                            .setValid(false)
                            .setUserId("")
                            .setMessage(message)
                            .build());

            AuthValidationClient.AuthValidationResult result = client.validate("token");

            assertFalse(result.isValid());
            assertEquals("", result.getUserId());
            assertEquals(message, result.getMessage());
            assertNotNull(result.getUserId());
        }
    }

    @Test
    void nullTokenIsSentAsEmptyString() {
        when(stub.validateUserSession(any())).thenReturn(
                ValidateUserSessionResponse.newBuilder()
                        .setValid(false)
                        .setUserId("")
                        .setMessage("登录凭证为空")
                        .build());

        client.validate(null);

        org.mockito.ArgumentCaptor<ValidateUserSessionRequest> captor =
                org.mockito.ArgumentCaptor.forClass(ValidateUserSessionRequest.class);
        verify(stub).validateUserSession(captor.capture());
        assertEquals("", captor.getValue().getSessionToken());
        assertNotNull(captor.getValue().getSessionToken());
    }

    @Test
    void productionBeanIsRemoteAndLocalIsNotAComponent() {
        assertNotNull(RemoteAuthValidationClient.class.getAnnotation(Component.class));
        assertNull(LocalAuthValidationClient.class.getAnnotation(Component.class));
    }

    @Test
    void dubboReferenceUsesFrontendGroupTripleAndStartupCheckOff() throws Exception {
        DubboReference ref = RemoteAuthValidationClient.class
                .getDeclaredField("frontendSessionService")
                .getAnnotation(DubboReference.class);
        assertEquals("frontend", ref.group());
        assertEquals("tri", ref.protocol());
        assertFalse(ref.check());
        assertEquals(8000, ref.timeout());
        assertEquals(1, ref.retries());
        assertEquals("", ref.tag());
        assertEquals(0, ref.methods().length);
    }
}
