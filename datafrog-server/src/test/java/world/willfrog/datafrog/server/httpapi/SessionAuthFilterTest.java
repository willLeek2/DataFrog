package world.willfrog.datafrog.server.httpapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import world.willfrog.datafrog.server.client.AuthValidationClient;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionAuthFilterTest {

    @Test
    void validateRuntimeFailureWrites503AndDoesNotContinue() throws ServletException, IOException {
        AuthValidationClient authValidationClient = mock(AuthValidationClient.class);
        when(authValidationClient.validate(anyString())).thenThrow(new RuntimeException("provider timeout"));
        SessionAuthFilter filter = new SessionAuthFilter(authValidationClient, new ProblemResponses(new ObjectMapper()));
        FilterChain filterChain = mock(FilterChain.class);
        MockHttpServletRequest request = apiRequest();
        request.addHeader("Authorization", "Bearer tok-1");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, filterChain);

        assertEquals(503, response.getStatus());
        assertTrue(response.getContentAsString().contains("AUTH_VALIDATION_UNAVAILABLE"));
        verify(filterChain, never()).doFilter(any(), any());
    }

    @Test
    void validAuthContinuesFilterChain() throws ServletException, IOException {
        AuthValidationClient authValidationClient = mock(AuthValidationClient.class);
        when(authValidationClient.validate("tok-ok"))
                .thenReturn(AuthValidationClient.AuthValidationResult.valid("7"));
        SessionAuthFilter filter = new SessionAuthFilter(authValidationClient, new ProblemResponses(new ObjectMapper()));
        FilterChain filterChain = mock(FilterChain.class);
        MockHttpServletRequest request = apiRequest();
        request.addHeader("Authorization", "Bearer tok-ok");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertEquals("7", request.getAttribute(AuthContext.USER_ID_ATTRIBUTE));
        assertEquals("tok-ok", request.getAttribute(AuthContext.SESSION_TOKEN_ATTRIBUTE));
    }

    private static MockHttpServletRequest apiRequest() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRequestURI(SessionAuthFilter.API_PREFIX + "/generation-tasks");
        return request;
    }
}
