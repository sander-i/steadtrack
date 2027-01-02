// SPDX-License-Identifier: MIT
package com.steadtrack.user.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.user.domain.AppUser;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code app_user} 数据访问。
 */
@Mapper
public interface AppUserMapper extends BaseMapper<AppUser> {

    /**
     * 按小写登录名查询未删除用户。
     */
    @Select("SELECT * FROM app_user WHERE username_lower = #{lower} AND deleted_at IS NULL")
    AppUser findByUsernameLower(@Param("lower") String usernameLower);

    /**
     * 按 ID 查询未删除用户。
     */
    @Select("SELECT * FROM app_user WHERE id = #{id} AND deleted_at IS NULL")
    AppUser findByIdActive(@Param("id") long id);

    /**
     * 查询当前令牌纪元；用户不存在或已删除时返回 null。
     */
    @Select("SELECT token_epoch FROM app_user WHERE id = #{id} AND deleted_at IS NULL")
    Integer findTokenEpoch(@Param("id") long id);

    /**
     * 递增令牌纪元（改密、停用、强制下线），使该用户全部已签发 access token 失效。
     */
    @Update("UPDATE app_user SET token_epoch = token_epoch + 1 WHERE id = #{id}")
    int bumpTokenEpoch(@Param("id") long id);

    /**
     * 更新密码哈希（自助改密）；调用方负责同时递增令牌纪元。
     */
    @Update("""
            UPDATE app_user
               SET password_hash = #{passwordHash},
                   updated_at    = now()
             WHERE id = #{id} AND deleted_at IS NULL
            """)
    int updatePasswordHash(@Param("id") long id, @Param("passwordHash") String passwordHash);

    /**
     * 系统管理员数量（用于「最后一个系统管理员不可停用」）。
     */
    @Select("SELECT count(*) FROM app_user WHERE system_admin = true AND status = 'ACTIVE' "
            + "AND deleted_at IS NULL")
    long countActiveSystemAdmins();

    /**
     * 管理员列表：关键字模糊匹配登录名/昵称/邮箱，按状态过滤。
     */
    @Select("""
            <script>
            SELECT * FROM app_user
             WHERE deleted_at IS NULL
            <if test="status != null and status != ''">
               AND status = #{status}
            </if>
            <if test="keyword != null and keyword != ''">
               AND (username ILIKE '%' || #{keyword} || '%'
                    OR display_name ILIKE '%' || #{keyword} || '%'
                    OR coalesce(email, '') ILIKE '%' || #{keyword} || '%')
            </if>
             ORDER BY id
            </script>
            """)
    List<AppUser> search(@Param("keyword") String keyword, @Param("status") String status);

    /**
     * 记录最近登录成功时间。
     */
    @Update("UPDATE app_user SET last_login_at = now() WHERE id = #{id}")
    int touchLastLogin(@Param("id") long id);

    /**
     * 个人资料更新（FR-USER-02）。
     *
     * <p>不能用 {@code updateById}：MyBatis-Plus 默认跳过 null 字段，
     * 导致「清空头像 / 清空邮箱」的 null 值写不进库。此处显式 SET 三列，
     * 传入 null 即为清空。</p>
     */
    @Update("""
            UPDATE app_user
               SET display_name = #{displayName},
                   avatar_url   = #{avatarUrl},
                   email        = #{email},
                   updated_at   = now()
             WHERE id = #{id} AND deleted_at IS NULL
            """)
    int updateProfile(@Param("id") long id,
            @Param("displayName") String displayName,
            @Param("avatarUrl") String avatarUrl,
            @Param("email") String email);
}
