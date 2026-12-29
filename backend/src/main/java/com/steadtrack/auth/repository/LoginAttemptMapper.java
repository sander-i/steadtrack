// SPDX-License-Identifier: MIT
package com.steadtrack.auth.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.auth.domain.LoginAttempt;
import java.time.OffsetDateTime;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code login_attempt} 数据访问（FR-AUTH-03）。
 */
@Mapper
public interface LoginAttemptMapper extends BaseMapper<LoginAttempt> {

    @Select("SELECT * FROM login_attempt WHERE username_lower = #{usernameLower}")
    LoginAttempt findByUsernameLower(@Param("usernameLower") String usernameLower);

    /**
     * 原子累加失败计数（架构设计 §5.1.3 的 upsert）。
     *
     * <p>语义：锁定期内再失败不累加；锁过期后从 0 重新计数；第 5 次失败置锁并清零。
     * {@code RETURNING} 返回累加后的行，避免「先 SELECT 再 UPDATE」的竞态。</p>
     *
     * <p>注意：{@code ON CONFLICT ... DO UPDATE} 的 {@code SET} 右侧引用 {@code la.*}
     * 一律是冲突前的旧行值（PostgreSQL 语义），两个 CASE 基于同一份旧值判断。</p>
     *
     * @return 累加后的当前行（含 failCount / lockedUntil）
     */
    @Select("""
            INSERT INTO login_attempt AS la
                (username_lower, fail_count, locked_until, last_failed_at, last_ip)
            VALUES
                (#{usernameLower}, 1, NULL, now(), CAST(#{ip} AS inet))
            ON CONFLICT (username_lower) DO UPDATE
            SET fail_count = CASE
                    WHEN la.locked_until IS NOT NULL AND la.locked_until > now() THEN la.fail_count
                    WHEN la.locked_until IS NOT NULL AND la.locked_until <= now() THEN 1
                    WHEN la.fail_count + 1 >= 5 THEN 0
                    ELSE la.fail_count + 1 END,
                locked_until = CASE
                    WHEN la.locked_until IS NOT NULL AND la.locked_until > now() THEN la.locked_until
                    WHEN la.locked_until IS NOT NULL AND la.locked_until <= now() THEN NULL
                    WHEN la.fail_count + 1 >= 5 THEN now() + interval '15 minutes'
                    ELSE NULL END,
                last_failed_at = now(),
                last_ip = EXCLUDED.last_ip
            RETURNING username_lower, fail_count, locked_until, last_failed_at, last_ip
            """)
    LoginAttempt recordFailure(@Param("usernameLower") String usernameLower, @Param("ip") String ip);

    @Update("DELETE FROM login_attempt WHERE username_lower = #{usernameLower}")
    int deleteByUsernameLower(@Param("usernameLower") String usernameLower);

    /**
     * 清理已过期锁定记录（无实际计数意义的残留行）。
     */
    @Update("""
            DELETE FROM login_attempt
             WHERE locked_until IS NOT NULL AND locked_until < #{before}
            """)
    int deleteExpiredLocks(@Param("before") OffsetDateTime before);
}
