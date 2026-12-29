// SPDX-License-Identifier: MIT
package com.steadtrack.common.config;

import com.steadtrack.common.web.TraceIdFilter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * MVC 基础配置：注册 {@link TraceIdFilter}（最高优先级），并仅在 dev 下放开本地前端 CORS。
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    /** 本地 Vite dev / preview 的默认端口。 */
    private static final String[] DEV_ORIGINS = {
            "http://localhost:5173",
            "http://127.0.0.1:5173",
            "http://localhost:4173",
            "http://127.0.0.1:4173"
    };

    private final Environment environment;

    public WebMvcConfig(Environment environment) {
        this.environment = environment;
    }

    @Bean
    public FilterRegistrationBean<TraceIdFilter> traceIdFilterRegistration() {
        FilterRegistrationBean<TraceIdFilter> registration =
                new FilterRegistrationBean<>(new TraceIdFilter());
        registration.setName("traceIdFilter");
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        if (!environment.matchesProfiles("dev")) {
            return;
        }
        registry.addMapping("/**")
                .allowedOrigins(DEV_ORIGINS)
                .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                .allowedHeaders("Authorization", "Content-Type", "If-Match", "X-Request-Id")
                .exposedHeaders("X-Request-Id", "ETag", "Retry-After")
                .allowCredentials(true)
                .maxAge(3600);
    }
}