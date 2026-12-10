package world.willfrog.datafrog.server.client;

import org.junit.jupiter.api.Test;
import world.willfrog.datafrog.server.config.DatafrogRuntimeConfigLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LocalAuthValidationClientTest {

    @Test
    void successUsesEmptyMessageNeverNull() {
        DatafrogRuntimeConfigLoader loader = mock(DatafrogRuntimeConfigLoader.class);
        when(loader.getHotAuthPassthroughUserId()).thenReturn("42");
        LocalAuthValidationClient client = new LocalAuthValidationClient("", loader);

        AuthValidationClient.AuthValidationResult result = client.validate("token");

        assertTrue(result.isValid());
        assertEquals("42", result.getUserId());
        assertEquals("", result.getMessage());
        assertNotNull(result.getMessage());
    }

    @Test
    void blankTokenUsesEmptyUserIdAndLockedMessage() {
        DatafrogRuntimeConfigLoader loader = mock(DatafrogRuntimeConfigLoader.class);
        when(loader.getHotAuthPassthroughUserId()).thenReturn("42");
        LocalAuthValidationClient client = new LocalAuthValidationClient("42", loader);

        AuthValidationClient.AuthValidationResult result = client.validate("");

        assertFalse(result.isValid());
        assertEquals("", result.getUserId());
        assertEquals(LocalAuthValidationClient.BLANK_TOKEN_MESSAGE, result.getMessage());
        assertNotNull(result.getUserId());
    }

    @Test
    void unconfiguredProviderUsesEmptyUserIdNeverNull() {
        DatafrogRuntimeConfigLoader loader = mock(DatafrogRuntimeConfigLoader.class);
        when(loader.getHotAuthPassthroughUserId()).thenReturn(null);
        LocalAuthValidationClient client = new LocalAuthValidationClient("", loader);

        AuthValidationClient.AuthValidationResult result = client.validate("token");

        assertFalse(result.isValid());
        assertEquals("", result.getUserId());
        assertEquals(LocalAuthValidationClient.PROVIDER_NOT_CONFIGURED_MESSAGE, result.getMessage());
        assertNotNull(result.getUserId());
        assertNotNull(result.getMessage());
    }

    @Test
    void factoryMethodsNeverReturnNullStrings() {
        AuthValidationClient.AuthValidationResult valid = AuthValidationClient.AuthValidationResult.valid("7");
        assertEquals("", valid.getMessage());
        AuthValidationClient.AuthValidationResult invalid = AuthValidationClient.AuthValidationResult.invalid(null);
        assertEquals("", invalid.getUserId());
        assertEquals("", invalid.getMessage());
    }
}
