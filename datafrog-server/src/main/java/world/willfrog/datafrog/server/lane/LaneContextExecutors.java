package world.willfrog.datafrog.server.lane;

import com.alibaba.ttl.threadpool.TtlExecutors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;

/**
 * 把当前线程的流量范围编号传入工作线程，不依赖 TransmittableThreadLocal 的 Java 代理。
 *
 * <p>{@link #wrap(ExecutorService)} 用 {@code TtlExecutors} 包装线程池：提交时捕获、
 * 执行时重放 {@code LaneContext} 使用的可传递线程本地变量。
 * {@link #capture(Runnable)} 在提交点拷贝快照，工作线程进入时恢复、退出时还原。</p>
 */
public final class LaneContextExecutors {

    private LaneContextExecutors() {
    }

    public static ExecutorService wrap(ExecutorService executor) {
        ExecutorService ttl = TtlExecutors.getTtlExecutorService(executor);
        return ttl != null ? ttl : executor;
    }

    public static ScheduledExecutorService wrap(ScheduledExecutorService executor) {
        ScheduledExecutorService ttl = TtlExecutors.getTtlScheduledExecutorService(executor);
        return ttl != null ? ttl : executor;
    }

    /**
     * 提交时拷贝当前 {@link LaneContext}，在工作线程恢复；任务结束后还原该工作线程进入前的值。
     */
    public static Runnable capture(Runnable task) {
        String snapshot = LaneContext.trafficScopeId();
        return () -> {
            String previous = LaneContext.trafficScopeId();
            LaneContext.restore(snapshot);
            try {
                task.run();
            } finally {
                LaneContext.restore(previous);
            }
        };
    }
}
