package world.willfrog.datafrog.server.httpapi;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;
import world.willfrog.datafrog.server.lane.LaneEntryProperties;

/**
 * HTTP 入口把请求头里的流量范围编号写入当前线程的 {@link LaneContext}，
 * 登录核验等出站调用即可读到同一通道名；请求结束时恢复进入前的值。
 *
 * <p>请求头 {@code X-AlphaFrog-Lane-Tag} 的值按原文字符串写入线程上下文。
 * 出站过滤器按 {@code LaneContext.officialDubboTag()} 写成 {@code dubbo.tag}。
 * 空白、主测试范围 {@code main-beta}、生产主范围 {@code stable} 不写入。
 * {@code AF_LANE_ENTRY_ENABLED} 未打开时跳过绑定。</p>
 */
public class LaneWebFilter extends OncePerRequestFilter {

    public static final String LANE_TAG_HEADER = "X-AlphaFrog-Lane-Tag";

    private final LaneEntryProperties properties;

    public LaneWebFilter(LaneEntryProperties properties) {
        this.properties = properties;
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain chain) throws ServletException, IOException {
        String previousScope = LaneContext.trafficScopeId();
        String previousMdc = MDC.get(LaneContext.MDC_LANE_TAG);
        LaneContext.clear();
        MDC.remove(LaneContext.MDC_LANE_TAG);
        try {
            if (properties.isEnabled()) {
                String laneTag = resolveLaneTag(request.getHeader(LANE_TAG_HEADER));
                if (laneTag != null) {
                    LaneContext.setTrafficScopeId(laneTag);
                    MDC.put(LaneContext.MDC_LANE_TAG, laneTag);
                }
            }
            chain.doFilter(request, response);
        } finally {
            LaneContext.restore(previousScope);
            if (previousMdc == null) {
                MDC.remove(LaneContext.MDC_LANE_TAG);
            } else {
                MDC.put(LaneContext.MDC_LANE_TAG, previousMdc);
            }
        }
    }

    /**
     * 去掉首尾空白后，空白与部署主范围不写入线程上下文；其余值按原文字符串采用。
     */
    private static String resolveLaneTag(String headerLaneTag) {
        if (headerLaneTag == null || headerLaneTag.isBlank()) {
            return null;
        }
        String laneTag = headerLaneTag.trim();
        if (laneTag.isEmpty() || LaneContext.isDeploymentMainScope(laneTag)) {
            return null;
        }
        return laneTag;
    }
}
