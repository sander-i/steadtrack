// SPDX-License-Identifier: MIT
package com.steadtrack.apitoken.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.apitoken.domain.ApiToken;
import com.steadtrack.common.mybatis.typehandler.StringArrayTypeHandler;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code api_token} 数据访问。
 */
@Mapper
public interface ApiTokenMapper extends BaseMapper<ApiToken> {

    /**
     * 鉴权点查：只返回未吊销的令牌；过期与用户状态由服务层判定。
     */
    @Select("SELECT * FROM api_token WHERE token_hash = #{hash} AND revoked_at IS NULL")
    @Results(id = "apiTokenResult", value = {
            @Result(column = "scopes", property = "scopes",
                    typeHandler = StringArrayTypeHandler.class)
    })
    ApiToken findActiveByHash(@Param("hash") String hash);

    /**
     * 某用户的令牌列表（含已吊销，供审计展示）。
     */
    @Select("SELECT * FROM api_token WHERE user_id = #{userId} ORDER BY created_at DESC, id")
    @ResultMap("apiTokenResult")
    List<ApiToken> selectByUser(@Param("userId") long userId);

    /**
     * 插入令牌。数组列显式指定 TypeHandler，避免注解 SQL 不经过实体的 autoResultMap。
     */
    @Insert("""
            INSERT INTO api_token
                (id, user_id, name, token_hash, token_prefix, scopes, expires_at, created_at)
            VALUES
                (#{id}, #{userId}, #{name}, #{tokenHash}, #{tokenPrefix},
                 #{scopes,typeHandler=com.steadtrack.common.mybatis.typehandler.StringArrayTypeHandler},
                 #{expiresAt}, #{createdAt})
            """)
    int insertToken(ApiToken token);

    /**
     * 记录最近使用时间；5 分钟节流，避免每个请求都写库。
     */
    @Update("""
            UPDATE api_token
               SET last_used_at = now()
             WHERE id = #{id}
               AND (last_used_at IS NULL OR last_used_at < now() - interval '5 minutes')
            """)
    int touchLastUsed(@Param("id") UUID id);

    /**
     * 吊销本人令牌（幂等：已吊销返回 0）。
     */
    @Update("""
            UPDATE api_token
               SET revoked_at = now()
             WHERE id = #{id} AND user_id = #{userId} AND revoked_at IS NULL
            """)
    int revoke(@Param("id") UUID id, @Param("userId") long userId);
}
