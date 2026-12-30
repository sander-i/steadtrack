// SPDX-License-Identifier: MIT
package com.steadtrack.user.api;

import java.util.List;

/**
 * 用户查询端口：供 auth / project 等业务模块使用，避免它们直接依赖 user 的 Mapper。
 *
 * <p>实现由 {@code user} 模块提供（{@code UserQueryService}）。</p>
 */
public interface UserQueryPort {

    /**
     * 按登录名（大小写不敏感）查用户。
     *
     * @return 用户快照；不存在返回 {@code null}
     */
    UserAuthSnapshot findByUsername(String username);

    /**
     * 按 ID 查用户。
     *
     * @return 用户快照；不存在或已删除返回 {@code null}
     */
    UserAuthSnapshot findById(long userId);

    /**
     * 搜索可邀请的候选用户：仅 ACTIVE、未删除，按用户 ID 倒序（稳定）。
     *
     * @param keyword 登录名 / 昵称 / 邮箱模糊关键字；空表示不过滤
     * @param limit   最多返回条数，{@code <= 0} 返回空列表
     */
    List<UserCandidate> searchActive(String keyword, int limit);
}
