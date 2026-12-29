// SPDX-License-Identifier: MIT
package com.steadtrack.ai.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.ai.security.AiExecutorAuthenticationFilter;
import com.steadtrack.ai.service.AiExecutorRegistry;
import jakarta.servlet.Filter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 执行器安全过滤器注册：仅挂在 Spring Security 过滤器链中，关闭 Servlet 容器重复注册。
 */
@Configuration
public class AiSecurityConfig {

    public static final String FILTER_BEAN_NAME = "aiExecutorAuthenticationFilter";

    @Bean(name = FILTER_BEAN_NAME)
    public Filter aiExecutorAuthenticationFilter(AiExecutorRegistry executorRegistry,
            ObjectMapper objectMapper) {
        return new AiExecutorAuthenticationFilter(executorRegistry, objectMapper);
    }

    @Bean
    public FilterRegistrationBean<Filter> aiExecutorAuthenticationFilterRegistration(
            @Qualifier(FILTER_BEAN_NAME) Filter filter) {
        FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }
}
