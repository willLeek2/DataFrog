package world.willfrog.datafrog.server.lane;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * HTTP 入口是否把请求头里的流量范围编号写入当前请求线程。
 *
 * <p>读取 {@code datafrog.lane.entry-enabled}，对应环境变量 {@code AF_LANE_ENTRY_ENABLED}。
 * 缺省关闭，关闭时入口过滤器不绑定。</p>
 */
@Component
public class LaneEntryProperties {

    private final boolean enabled;

    public LaneEntryProperties(@Value("${datafrog.lane.entry-enabled:false}") boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }
}
