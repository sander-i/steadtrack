// SPDX-License-Identifier: MIT
package com.steadtrack.project.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.ProjectRolePort;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.util.TraceIds;
import jakarta.servlet.http.HttpServletRequest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 项目路径下的方法级鉴权失败映射。
 *
 * <p>{@code @PreAuthorize("@perm.has(...)")} 拒绝时 Spring 抛 {@link AccessDeniedException}，
 * 默认会落到通用 2009。但 FR-PROJ-02 要求「移除后立即失去项目权限」能区分
 * <b>非项目成员（3010）</b> 与 <b>项目角色不足（3011）</b>，因此这里按路径中的
 * projectKey 再查一次角色，返回精确错误码。非项目路径保持通用 2009。</p>
 *
 * <p>优先级高于 {@code GlobalExceptionHandler}，只影响本项目路径。</p>
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ProjectAccessDeniedAdvice {

    private static final Logger log = LoggerFactory.getLogger(ProjectAccessDeniedAdvice.class);

    private static final Pattern PROJECT_PATH = Pattern.compile("^/api/v1/projects/([^/]+)(?:/.*)?$");

    private final ProjectRolePort projectRolePort;

    public ProjectAccessDeniedAdvice(ProjectRolePort projectRolePort) {
        this.projectRolePort = projectRolePort;
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Object>> handle(AccessDeniedException ex,
            HttpServletRequest request) {
        String key = projectKeyOf(request);
        ErrorCode errorCode = ErrorCode.FORBIDDEN;
        if (key != null) {
            SteadTrackPrincipal principal = currentPrincipal();
            if (principal != null) {
                errorCode = projectRolePort.roleOf(key, principal.userId()) == null
                        ? ErrorCode.NOT_PROJECT_MEMBER
                        : ErrorCode.PROJECT_ROLE_INSUFFICIENT;
            }
        }
        log.warn("project access denied key={} code={} path={} traceId={}", key, errorCode.code(),
                request.getRequestURI(), TraceIds.current());
        ApiResponse<Object> body = new ApiResponse<>(errorCode.code(), errorCode.message(), null,
                TraceIds.current());
        return ResponseEntity.status(errorCode.httpStatus()).body(body);
    }

    private static String projectKeyOf(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            uri = uri.substring(contextPath.length());
        }
        Matcher matcher = PROJECT_PATH.matcher(uri);
        return matcher.matches() ? matcher.group(1) : null;
    }

    private static SteadTrackPrincipal currentPrincipal() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        return authentication.getPrincipal() instanceof SteadTrackPrincipal principal ? principal : null;
    }
}
