// SPDX-License-Identifier: MIT
package com.steadtrack.common.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.steadtrack.common.mybatis.typehandler.StringArrayTypeHandler;
import com.steadtrack.common.mybatis.typehandler.UuidTypeHandler;
import java.util.UUID;
import org.apache.ibatis.type.JdbcType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis-Plus 插件：PostgreSQL 分页 + 乐观锁。
 *
 * <p>P0 不启用逻辑删除全局配置；软删除由业务 SQL 显式处理（架构设计 §5.7）。</p>
 */
@Configuration
public class MybatisPlusConfig {

    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.POSTGRE_SQL);
        pagination.setOverflow(false);
        interceptor.addInnerInterceptor(pagination);
        interceptor.addInnerInterceptor(new OptimisticLockerInnerInterceptor());
        return interceptor;
    }

    /**
     * 注册 UUID 类型处理器（MyBatis 无内置，PostgreSQL {@code uuid} 列必需）。
     */
    @Bean
    public ConfigurationCustomizer steadTrackTypeHandlerCustomizer() {
        return configuration -> {
            configuration.getTypeHandlerRegistry()
                    .register(UUID.class, JdbcType.OTHER, new UuidTypeHandler());
            configuration.getTypeHandlerRegistry()
                    .register(UUID.class, JdbcType.VARCHAR, new UuidTypeHandler());
            configuration.getTypeHandlerRegistry()
                    .register(UUID.class, new UuidTypeHandler());
            configuration.getTypeHandlerRegistry()
                    .register(String[].class, JdbcType.ARRAY, new StringArrayTypeHandler());
        };
    }
}