package world.willfrog.datafrog.server.httpapi;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;
import world.willfrog.datafrog.server.lane.LaneContextExecutors;
import world.willfrog.datafrog.server.lane.LaneEntryProperties;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LaneWebFilterTest {

    @AfterEach
    void clearLaneContext() {
        LaneContext.clear();
    }

    @Test
    void enabledFilterWritesTrafficScopeFromHeader() throws ServletException, IOException {
        String seen = runFilter(true, "scope-req09");
        assertEquals("scope-req09", seen);
        assertNull(LaneContext.trafficScopeId());
    }

    @Test
    void blankMainBetaAndStableDoNotBind() throws ServletException, IOException {
        assertNull(runFilter(true, "  "));
        assertNull(runFilter(true, "main-beta"));
        assertNull(runFilter(true, "stable"));
        assertNull(LaneContext.officialDubboTag());
    }

    @Test
    void disabledFilterIgnoresHeader() throws ServletException, IOException {
        assertNull(runFilter(false, "scope-req09"));
    }

    @Test
    void laneFilterOrderIsBeforeSessionAuth() {
        assertTrue(LaneEntryConfiguration.LANE_WEB_FILTER_ORDER
                < LaneEntryConfiguration.SESSION_AUTH_FILTER_ORDER);
    }

    @Test
    void captureRestoresSnapshotOnWorkerThread() {
        LaneContext.setTrafficScopeId("scope-async");
        AtomicReference<String> seen = new AtomicReference<>();
        Runnable captured = LaneContextExecutors.capture(() -> seen.set(LaneContext.trafficScopeId()));
        LaneContext.clear();
        captured.run();
        assertEquals("scope-async", seen.get());
        assertNull(LaneContext.trafficScopeId());
    }

    private static String runFilter(boolean enabled, String header) throws ServletException, IOException {
        LaneWebFilter filter = new LaneWebFilter(new LaneEntryProperties(enabled));
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (header != null) {
            request.addHeader(LaneWebFilter.LANE_TAG_HEADER, header);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> seen = new AtomicReference<>();
        MockFilterChain chain = new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse res) {
                seen.set(LaneContext.trafficScopeId());
            }
        };
        filter.doFilter(request, response, chain);
        return seen.get();
    }
}
