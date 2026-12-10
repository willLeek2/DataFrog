package world.willfrog.datafrog.server.httpapi;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import world.willfrog.datafrog.server.lane.LaneEntryProperties;

/**
 * 把入口泳道过滤器注册到 Servlet 链，并排在登录过滤器之前，
 * 使登录核验出站时已经带上通道名。
 */
@Configuration(proxyBeanMethods = false)
public class LaneEntryConfiguration {

    /** 入口泳道过滤器顺序，小于登录过滤器。 */
    public static final int LANE_WEB_FILTER_ORDER = 100;

    /** 登录过滤器顺序，大于入口泳道过滤器。 */
    public static final int SESSION_AUTH_FILTER_ORDER = 200;

    @Bean
    LaneWebFilter laneWebFilter(LaneEntryProperties properties) {
        return new LaneWebFilter(properties);
    }

    @Bean
    FilterRegistrationBean<LaneWebFilter> laneWebFilterRegistration(LaneWebFilter filter) {
        FilterRegistrationBean<LaneWebFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setName("laneWebFilter");
        registration.setOrder(LANE_WEB_FILTER_ORDER);
        registration.addUrlPatterns("/*");
        return registration;
    }

    @Bean
    FilterRegistrationBean<SessionAuthFilter> sessionAuthFilterRegistration(SessionAuthFilter filter) {
        FilterRegistrationBean<SessionAuthFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setName("sessionAuthFilter");
        registration.setOrder(SESSION_AUTH_FILTER_ORDER);
        registration.addUrlPatterns("/*");
        return registration;
    }
}
