// SPDX-License-Identifier: MIT
package com.steadtrack.notification.dto;

import java.util.List;
import lombok.Getter;
import lombok.Setter;

/**
 * 通知列表查询参数（设计 §4.6）。
 *
 * <p>由服务层归一化后交给 Mapper 的动态 SQL（{@code #{q.xxx}}）：
 * 集合为空表示不过滤；{@code unreadOnly=false} 表示不过滤已读状态。</p>
 */
@Getter
@Setter
public class NotificationPageQuery {

    /** {@code unread} = 只看未读；{@code all} = 全部。 */
    private String status = "all";

    private int page = 1;

    private int size = 20;

    /** 项目 key 筛选（可空）。 */
    private String projectKey;

    /** 类型多值，OR 语义；空表示不过滤。 */
    private List<String> types;

    /** 由 {@link #status} 归一化而来，供 SQL 使用。 */
    private boolean unreadOnly;

    private int limit;

    private long offset;
}
