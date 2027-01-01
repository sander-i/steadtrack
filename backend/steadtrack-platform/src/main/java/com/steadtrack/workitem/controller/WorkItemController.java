// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.Etag;
import com.steadtrack.common.web.Paging;
import com.steadtrack.workitem.dto.ActivityResponse;
import com.steadtrack.workitem.dto.ChildAttachRequest;
import com.steadtrack.workitem.dto.ChildrenResponse;
import com.steadtrack.workitem.dto.ExternalLinkResponse;
import com.steadtrack.workitem.dto.IterationRefResponse;
import com.steadtrack.workitem.dto.WorkItemCreateRequest;
import com.steadtrack.workitem.dto.WorkItemEventResponse;
import com.steadtrack.workitem.dto.WorkItemFacetsResponse;
import com.steadtrack.workitem.dto.WorkItemPatchRequest;
import com.steadtrack.workitem.dto.WorkItemResponse;
import com.steadtrack.workitem.service.WorkItemCommandService;
import com.steadtrack.workitem.service.WorkItemFilterParser;
import com.steadtrack.workitem.service.WorkItemParentService;
import com.steadtrack.workitem.service.WorkItemQueryService;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工作项接口（P3 + P4，FR-ITEM-01 ~ 05 / 07 / 09 / 10）。
 *
 * <p>项目路径下的接口用 {@code @PreAuthorize("@perm.has(#key, ...)")} 做项目级粗粒度
 * 拦截；只有 itemKey 的路径在服务层做成员/对象级判定（架构设计 §5.2.2「双保险」）。</p>
 */
@RestController
public class WorkItemController {

    private static final int MAX_PAGE_SIZE = 100;

    private final WorkItemQueryService queryService;
    private final WorkItemCommandService commandService;
    private final WorkItemParentService parentService;

    public WorkItemController(WorkItemQueryService queryService,
            WorkItemCommandService commandService,
            WorkItemParentService parentService) {
        this.queryService = queryService;
        this.commandService = commandService;
        this.parentService = parentService;
    }

    /**
     * 项目内工作项列表：组合筛选 + 四种排序 + 分页（FR-ITEM-09 / FR-ITEM-10）。
     *
     * <p>查询参数全部可选；多值参数支持重复 key 与逗号分隔。非法值统一 1001。</p>
     */
    @GetMapping("/api/v1/projects/{key}/work-items")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ApiResponse<PageResult<WorkItemResponse>> list(@PathVariable("key") String key,
            @ParameterObject WorkItemQueryParams params) {
        WorkItemFilterParser.ListQuery query =
                WorkItemFilterParser.parseList(params.toMultiValueMap());
        return ApiResponse.ok(queryService.list(key, query.filter()));
    }

    /**
     * 模块 / 标签筛选项候选（facets）：只统计未删除工作项，与当前筛选、分页无关。
     *
     * <p>归档项目允许只读查询；每个维度按 count DESC、value ASC 最多返回 100 个值。</p>
     */
    @GetMapping("/api/v1/projects/{key}/work-items/facets")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ApiResponse<WorkItemFacetsResponse> facets(@PathVariable("key") String key) {
        return ApiResponse.ok(queryService.facets(key));
    }

    /**
     * 项目动态：最近工作项事件（M6 / 项目概览右栏）。
     */
    @GetMapping("/api/v1/projects/{key}/activity")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ApiResponse<java.util.List<ActivityResponse>> activity(@PathVariable("key") String key,
            @RequestParam(defaultValue = "10") int limit) {
        int safeLimit = Paging.size(limit, 50);
        return ApiResponse.ok(queryService.activity(key, safeLimit));
    }

    /**
     * 创建工作项；响应头 ETag 为初始版本（0）。
     */
    @PostMapping("/api/v1/projects/{key}/work-items")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).CREATE_ITEM)")
    public ResponseEntity<ApiResponse<WorkItemResponse>> create(
            @PathVariable("key") String key,
            @RequestBody WorkItemCreateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        WorkItemResponse response = commandService.create(key, request, principal);
        return ResponseEntity.ok()
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }

    /**
     * 详情：已删除项仅具备 DELETE_ITEM 者可读（用于恢复）。
     */
    @GetMapping("/api/v1/work-items/{itemKey}")
    public ResponseEntity<ApiResponse<WorkItemResponse>> get(@PathVariable String itemKey) {
        WorkItemResponse response = queryService.get(itemKey);
        return ResponseEntity.ok()
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }

    /**
     * 工作项自身及所有后代挂载的去重迭代。
     */
    @GetMapping("/api/v1/work-items/{itemKey}/iterations")
    public ApiResponse<java.util.List<IterationRefResponse>> iterations(
            @PathVariable String itemKey) {
        return ApiResponse.ok(queryService.iterations(itemKey));
    }

    /**
     * 编辑：If-Match 必填；缺失 4004（428），格式非法 4005（400）。
     * P4 新增可选 {@code parentId}（null = 脱离父项）。
     */
    @PatchMapping("/api/v1/work-items/{itemKey}")
    public ResponseEntity<ApiResponse<WorkItemResponse>> patch(
            @PathVariable String itemKey,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody WorkItemPatchRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        long expectedVersion = Etag.parse(ifMatch);
        WorkItemResponse response = commandService.patch(itemKey, expectedVersion, request,
                principal);
        return ResponseEntity.ok()
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }

    /**
     * 软删除：If-Match 可选，出现则校验版本；已删除时幂等 204。
     */
    @DeleteMapping("/api/v1/work-items/{itemKey}")
    public ResponseEntity<Void> delete(
            @PathVariable String itemKey,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        Long expectedVersion = ifMatch == null || ifMatch.isBlank() ? null : Etag.parse(ifMatch);
        commandService.delete(itemKey, expectedVersion, principal);
        return ResponseEntity.noContent().build();
    }

    /**
     * 恢复软删除（DELETE_ITEM）。
     */
    @PostMapping("/api/v1/work-items/{itemKey}/restore")
    public ResponseEntity<ApiResponse<WorkItemResponse>> restore(
            @PathVariable String itemKey,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        WorkItemResponse response = commandService.restore(itemKey, principal);
        return ResponseEntity.ok()
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }

    /**
     * 事件分页（at DESC, id DESC）；已删除工作项的历史仍可查。
     */
    @GetMapping("/api/v1/work-items/{itemKey}/events")
    public ApiResponse<PageResult<WorkItemEventResponse>> events(
            @PathVariable String itemKey,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        int safePage = Paging.page(page);
        int safeSize = Paging.size(size, MAX_PAGE_SIZE);
        return ApiResponse.ok(queryService.events(itemKey, safePage, safeSize));
    }

    /**
     * 外部链接列表（STEADTRACK-33）：仅 itemKey 路径，成员与 VIEW 权限、已删除 4002
     * 语义在服务层统一处理。标题始终非空，不含 Token 或内部错误。
     */
    @GetMapping("/api/v1/work-items/{itemKey}/external-links")
    public ApiResponse<java.util.List<ExternalLinkResponse>> externalLinks(
            @PathVariable String itemKey) {
        return ApiResponse.ok(queryService.externalLinks(itemKey));
    }

    /**
     * 子项列表 + 进度（FR-ITEM-05）：成员可读；已删子项不列出。
     */
    @GetMapping("/api/v1/work-items/{itemKey}/children")
    public ApiResponse<ChildrenResponse> children(@PathVariable String itemKey) {
        return ApiResponse.ok(parentService.children(itemKey));
    }

    /**
     * 挂载子项：父项必须为 REQUIREMENT；权限 EDIT_ANY 或（EDIT_OWN 且为父项
     * reporter/assignee）。返回挂载后的子项列表与进度。
     */
    @PostMapping("/api/v1/work-items/{itemKey}/children")
    public ApiResponse<ChildrenResponse> attachChild(@PathVariable String itemKey,
            @RequestBody(required = false) ChildAttachRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        if (request == null || request.childKey() == null || request.childKey().isBlank()) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "childKey 不能为空");
        }
        return ApiResponse.ok(parentService.attach(itemKey, request.childKey().trim(), principal));
    }

    /**
     * 解除子项：子项无父项或挂在他处时仍 204（幂等）。
     */
    @DeleteMapping("/api/v1/work-items/{itemKey}/children/{childKey}")
    public ResponseEntity<Void> detachChild(@PathVariable String itemKey,
            @PathVariable String childKey,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        parentService.detach(itemKey, childKey, principal);
        return ResponseEntity.noContent().build();
    }
}