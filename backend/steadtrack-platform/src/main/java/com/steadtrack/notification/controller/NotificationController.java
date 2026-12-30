// SPDX-License-Identifier: MIT
package com.steadtrack.notification.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.notification.dto.MarkAllReadResponse;
import com.steadtrack.notification.dto.NotificationPageQuery;
import com.steadtrack.notification.dto.NotificationResponse;
import com.steadtrack.notification.dto.UnreadCountResponse;
import com.steadtrack.notification.service.NotificationService;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 站内通知接口（设计 §4.6）。
 *
 * <p><b>刻意不加 {@code @PreAuthorize}</b>：通知按 {@code user_id} 隔离，不存在
 * 「项目级」视角——任何登录用户都只能看到/操作自己的通知。所有权校验在服务层
 * 按记录判定（6002），而非按项目角色。登录本身由 {@code SecurityConfig}
 * 的 {@code anyRequest().authenticated()} 兜住。</p>
 */
@RestController
@RequestMapping("/api/v1/notifications")
public class NotificationController {

    private final NotificationService notificationService;

    public NotificationController(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    /**
     * 通知列表：status / project / type 组合过滤，分页。
     *
     * <p>{@code type} 用单个 {@code String} 接收（逗号分隔多值），切分与合法性
     * 校验交给服务层：非法类型返回 6003，与查询参数解析放在一处便于复用。</p>
     */
    @GetMapping
    public ApiResponse<PageResult<NotificationResponse>> list(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String project,
            @RequestParam(required = false) String type,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        NotificationPageQuery query = new NotificationPageQuery();
        query.setStatus(status);
        query.setPage(page);
        query.setSize(size);
        query.setProjectKey(project);
        query.setTypes(type == null ? null : List.of(type));
        return ApiResponse.ok(notificationService.list(query, principal.userId()));
    }

    /**
     * 未读数：铃铛轮询入口，走部分索引。
     */
    @GetMapping("/unread-count")
    public ApiResponse<UnreadCountResponse> unreadCount(
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(new UnreadCountResponse(
                notificationService.unreadCountInt(principal.userId())));
    }

    /**
     * 标记单条已读（幂等）：已读也返回 200 与当前记录。
     */
    @PostMapping("/{id}/read")
    public ApiResponse<NotificationResponse> markRead(@PathVariable long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(notificationService.markRead(id, principal.userId()));
    }

    /**
     * 全部已读；可选 {@code project} 限定到单个项目。
     */
    @PostMapping("/read-all")
    public ApiResponse<MarkAllReadResponse> markAllRead(
            @RequestParam(required = false) String project,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        int updated = notificationService.markAllRead(principal.userId(), project);
        return ApiResponse.ok(new MarkAllReadResponse(updated));
    }

    /**
     * 物理删除（幂等）：不存在也返回 204。
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        notificationService.delete(id, principal.userId());
        return ResponseEntity.noContent().build();
    }
}
