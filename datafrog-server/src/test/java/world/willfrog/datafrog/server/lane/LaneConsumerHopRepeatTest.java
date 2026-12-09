package world.willfrog.datafrog.server.lane;

import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcInvocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import world.willfrog.alphafrogmicro.common.lane.LaneConsumerHopFilter;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LaneConsumerHopRepeatTest {

    @AfterEach
    void reset() {
        LaneContext.clear();
        MDC.clear();
        RpcContext.removeContext();
        RpcContext.removeServerContext();
    }

    @Test
    void twoInvokesWriteTheSameOfficialDubboTag() {
        LaneContext.setTrafficScopeId("lane-test");
        LaneConsumerHopFilter filter = new LaneConsumerHopFilter();
        List<String> tags = new ArrayList<>();
        Invoker<Object> invoker = invoker(invocation -> {
            tags.add(invocation.getAttachment(LaneContext.DUBBO_TAG_KEY));
            return mock(Result.class);
        });

        filter.invoke(invoker, new RpcInvocation());
        filter.invoke(invoker, new RpcInvocation());

        assertEquals(List.of("lane-test", "lane-test"), tags);
        assertEquals("lane-test", LaneContext.officialDubboTag());
    }

    @SuppressWarnings("unchecked")
    private static Invoker<Object> invoker(java.util.function.Function<Invocation, Result> body) {
        Invoker<Object> invoker = mock(Invoker.class);
        when(invoker.invoke(any())).thenAnswer(invocation -> body.apply(invocation.getArgument(0)));
        when(invoker.getInterface()).thenAnswer(ignored -> Object.class);
        return invoker;
    }
}
