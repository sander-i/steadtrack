// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.Paging;
import com.steadtrack.workitem.dto.CommentCreateRequest;
import com.steadtrack.workitem.dto.CommentResponse;
import com.steadtrack.workitem.dto.CommentUpdateRequest;
import com.steadtrack.workitem.service.CommentService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 评论接口（FR-ITEM-06）。
 *
 * <p>路径不含 projectKey，成员与对象级权限在服务层判定。</p>
 */
@RestController
public class CommentController {

    private static final int MAX_PAGE_SIZE = 100;

    private final CommentService commentService;

    public CommentController(CommentService commentService) {
        this.commentService = commentService;
    }

    /**
     * 评论分页（created_at DESC, id DESC：第 1 页为最新）；
     * 已删评论返回占位，工作项已删除时仍可读。
     */
    @GetMapping("/api/v1/work-items/{itemKey}/comments")
    public ApiResponse<PageResult<CommentResponse>> list(@PathVariable String itemKey,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        int safePage = Paging.page(page);
        int safeSize = Paging.size(size, MAX_PAGE_SIZE);
        return ApiResponse.ok(commentService.list(itemKey, safePage, safeSize, principal));
    }

    /**
     * 创建评论：项目成员且具备 CREATE_ITEM / EDIT_ANY / EDIT_OWN 之一。
     */
    @PostMapping("/api/v1/work-items/{itemKey}/comments")
    public ResponseEntity<ApiResponse<CommentResponse>> create(
            @PathVariable String itemKey,
            @RequestBody(required = false) CommentCreateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ResponseEntity.ok(ApiResponse.ok(
                commentService.create(itemKey, request, principal)));
    }

    /**
     * 编辑评论：仅作者本人，创建后 5 分钟内。
     */
    @PatchMapping("/api/v1/comments/{id}")
    public ApiResponse<CommentResponse> update(@PathVariable long id,
            @RequestBody(required = false) CommentUpdateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(commentService.update(id, request, principal));
    }

    /**
     * 软删除评论：作者本人或项目 OWNER/ADMIN；幂等 204。
     */
    @DeleteMapping("/api/v1/comments/{id}")
    public ResponseEntity<Void> delete(@PathVariable long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        commentService.delete(id, principal);
        return ResponseEntity.noContent().build();
    }
}