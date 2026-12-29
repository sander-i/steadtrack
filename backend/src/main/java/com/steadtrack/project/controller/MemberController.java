// SPDX-License-Identifier: MIT
package com.steadtrack.project.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.project.dto.MemberInviteRequest;
import com.steadtrack.project.dto.MemberResponse;
import com.steadtrack.project.dto.MemberRoleUpdateRequest;
import com.steadtrack.project.service.MemberService;
import com.steadtrack.user.api.UserCandidate;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 项目成员接口（FR-PROJ-02）。
 */
@RestController
@RequestMapping("/api/v1/projects/{key}")
public class MemberController {

    private final MemberService memberService;

    public MemberController(MemberService memberService) {
        this.memberService = memberService;
    }

    @GetMapping("/members")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ApiResponse<List<MemberResponse>> list(@PathVariable String key) {
        return ApiResponse.ok(memberService.list(key));
    }

    /**
     * 邀请候选用户：项目成员管理权限即可查询，非系统管理员也可用。
     */
    @GetMapping("/invite-candidates")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).MANAGE_MEMBER)")
    public ApiResponse<List<UserCandidate>> inviteCandidates(@PathVariable String key,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.ok(memberService.inviteCandidates(key, keyword, limit));
    }

    @PostMapping("/members")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).MANAGE_MEMBER)")
    public ApiResponse<MemberResponse> invite(@PathVariable String key,
            @Valid @RequestBody MemberInviteRequest request) {
        return ApiResponse.ok(memberService.invite(key, request));
    }

    @PatchMapping("/members/{userId}")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).MANAGE_MEMBER)")
    public ApiResponse<MemberResponse> updateRole(@PathVariable String key,
            @PathVariable long userId,
            @Valid @RequestBody MemberRoleUpdateRequest request) {
        return ApiResponse.ok(memberService.updateRole(key, userId, request));
    }

    @DeleteMapping("/members/{userId}")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).MANAGE_MEMBER)")
    public ResponseEntity<Void> remove(@PathVariable String key, @PathVariable long userId) {
        memberService.remove(key, userId);
        return ResponseEntity.noContent().build();
    }
}
