// SPDX-License-Identifier: MIT
package com.steadtrack.auth.repository;

import java.time.OffsetDateTime;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code access_token_blacklist} 数据访问（V6，评审决策 D-06）。
 */
@Mapper
public interface AccessTokenBlacklistMapper {

    /**
     * 是否已吊销（主键点查）。
     */
    @Select("SELECT EXISTS (SELECT 1 FROM access_token_blacklist WHERE jti = #{jti})")
    boolean existsByJti(@Param("jti") UUID jti);

    /**
     * 写入黑名单；重复登出幂等。
     */
    @Insert("""
            INSERT INTO access_token_blacklist (jti, user_id, expires_at, reason)
            VALUES (#{jti}, #{userId}, #{expiresAt}, #{reason})
            ON CONFLICT (jti) DO NOTHING
            """)
    int insertIfAbsent(@Param("jti") UUID jti, @Param("userId") long userId,
            @Param("expiresAt") OffsetDateTime expiresAt, @Param("reason") String reason);

    /**
     * 清理过期条目（过期后 JWT 自身已失效，无需保留）。
     */
    @Update("DELETE FROM access_token_blacklist WHERE expires_at < #{before}")
    int deleteExpiredBefore(@Param("before") OffsetDateTime before);
}
