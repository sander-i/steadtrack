// SPDX-License-Identifier: MIT
package com.steadtrack.user.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.Paging;
import com.steadtrack.user.dto.UserCreateRequest;
import com.steadtrack.user.dto.UserResponse;
import com.steadtrack.user.dto.UserUpdateRequest;
import com.steadtrack.user.service.UserService;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户管理（管理员，FR-USER-01）。
 */
@RestController
@RequestMapping("/api/v1/users")
@PreAuthorize("hasRole('SYS_ADMIN')")
public class UserController {

    private final UserService userService;

    public UserController(UserService userService) {
        this.userService = userService;
    }

    @GetMapping
    public ApiResponse<PageResult<UserResponse>> list(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        int safePage = Paging.page(page);
        int safeSize = Paging.size(size);
        return ApiResponse.ok(userService.list(keyword, status, safePage, safeSize));
    }

    @PostMapping
    public ApiResponse<UserResponse> create(@Valid @RequestBody UserCreateRequest request) {
        return ApiResponse.ok(userService.create(request));
    }

    @PatchMapping("/{id}")
    public ApiResponse<UserResponse> update(@PathVariable long id,
            @Valid @RequestBody UserUpdateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(userService.update(id, request, principal.userId()));
    }
}
