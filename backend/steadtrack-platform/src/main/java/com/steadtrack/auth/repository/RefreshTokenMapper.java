// SPDX-License-Identifier: MIT
package com.steadtrack.auth.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.auth.domain.RefreshToken;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code refresh_token} 数据访问。
 */
@Mapper
public interface RefreshTokenMapper extends BaseMapper<RefreshToken> {

    @Select("SELECT * FROM refresh_token WHERE token_hash = #{hash}")
    RefreshToken findByHash(@Param("hash") String tokenHash);

    @Insert("""
            INSERT INTO refresh_token
                (user_id, token_hash, family_id, expires_at, user_agent, ip)
            VALUES
                (#{userId}, #{tokenHash}, #{familyId}, #{expiresAt}, #{userAgent},
                 CAST(#{ip} AS inet))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insertToken(RefreshToken token);

    /**
     * 轮换旧令牌：条件更新，防并发双刷。
     *
     * @return 受影响行数；0 表示已被并发刷新抢先
     */
    @Update("""
            UPDATE refresh_token
               SET revoked_at = now(), revoke_reason = 'ROTATED', replaced_by = #{replacedBy}
             WHERE id = #{id} AND revoked_at IS NULL
            """)
    int markRotated(@Param("id") long id, @Param("replacedBy") long replacedBy);

    /**
     * 吊销单条令牌（登出）。
     *
     * @return 受影响行数；0 表示已吊销（幂等）
     */
    @Update("""
            UPDATE refresh_token
               SET revoked_at = now(), revoke_reason = #{reason}
             WHERE token_hash = #{hash} AND revoked_at IS NULL
            """)
    int revokeByHash(@Param("hash") String hash, @Param("reason") String reason);

    /**
     * 吊销整条令牌族（复用检测）。
     */
    @Update("""
            UPDATE refresh_token
               SET revoked_at = now(), revoke_reason = #{reason}
             WHERE family_id = #{familyId} AND revoked_at IS NULL
            """)
    int revokeFamily(@Param("familyId") UUID familyId, @Param("reason") String reason);

    /**
     * 吊销某用户全部有效令牌（改密、停用、强制下线）。
     */
    @Update("""
            UPDATE refresh_token
               SET revoked_at = now(), revoke_reason = #{reason}
             WHERE user_id = #{userId} AND revoked_at IS NULL
            """)
    int revokeAllOfUser(@Param("userId") long userId, @Param("reason") String reason);

    /**
     * 清理过期令牌（保留 30 天供审计追溯）。
     *
     * @return 删除行数
     */
    @Update("DELETE FROM refresh_token WHERE expires_at < #{before}")
    int deleteExpiredBefore(@Param("before") OffsetDateTime before);
}
