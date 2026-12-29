// SPDX-License-Identifier: MIT
package com.steadtrack.user.repository;

import com.steadtrack.user.domain.UserPreferenceRow;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * {@code user_preference} 数据访问（FR-LIST-01）。
 *
 * <p>jsonb 列用 {@code ::text} 读出、用 {@code CAST(... AS jsonb)} 写入，
 * 避免引入额外类型处理器；对象语义由数据库 CHECK 与应用双重校验。</p>
 */
@Mapper
public interface UserPreferenceMapper {

    /**
     * 按用户读取偏好；无记录返回 {@code null}。
     */
    @Select("""
            SELECT user_id,
                   list_columns::text   AS list_columns,
                   board_settings::text AS board_settings,
                   extra::text          AS extra,
                   updated_at
              FROM user_preference
             WHERE user_id = #{userId}
            """)
    UserPreferenceRow findByUserId(@Param("userId") long userId);

    /**
     * upsert：一用户一行；listColumns / boardSettings 整体覆盖，extra 按键合并。
     *
     * <p>{@code extra} 是多个功能共享的扩展位（通知偏好、收藏、保存视图）。
     * 用 {@code jsonb ||} 合并，保证并发写入不同子键时互不覆盖；显式删除
     * extra 子键不在当前产品范围内。</p>
     */
    @Insert("""
            INSERT INTO user_preference (user_id, list_columns, board_settings, extra)
            VALUES (#{userId}, CAST(#{listColumns} AS jsonb), CAST(#{boardSettings} AS jsonb),
                    CAST(#{extra} AS jsonb))
            ON CONFLICT (user_id) DO UPDATE
               SET list_columns   = EXCLUDED.list_columns,
                   board_settings = EXCLUDED.board_settings,
                   extra          = user_preference.extra || EXCLUDED.extra,
                   updated_at     = now()
            """)
    int upsert(@Param("userId") long userId,
            @Param("listColumns") String listColumns,
            @Param("boardSettings") String boardSettings,
            @Param("extra") String extra);
}