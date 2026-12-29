// SPDX-License-Identifier: MIT
package com.steadtrack.common.web;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.util.TraceIds;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.servlet.error.ErrorController;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 容器级错误的统一信封（D-04）。
 *
 * <p>有些错误在进入 DispatcherServlet 之前就被拒掉，{@code @RestControllerAdvice} 抓不到：
 * Spring Security 的 {@code StrictHttpFirewall} 会拒绝双斜杠路径
 * （{@code /api/v1/work-items//events}）、{@code %2e} 编码等，容器随后转发到
 * {@code /error}，默认由 {@code BasicErrorController} 返回
 * {@code {"timestamp","status","error","path"}}，破坏「所有失败响应同一信封」的约定。</p>
 *
 * <p>这里接管 {@code /error}，把它转成 {@code {code, message, data, traceId}}。
 * 只保留状态码语义，不回显原始路径与异常细节。</p>
 */
@RestController
public class ApiErrorController implements ErrorController {

    private static final Logger log = LoggerFactory.getLogger(ApiErrorController.class);

    @RequestMapping("${server.error.path:/error}")
    public ResponseEntity<ApiResponse<Object>> error(HttpServletRequest request) {
        Object statusAttribute = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        int status = statusAttribute instanceof Integer value ? value : 500;
        ErrorCode errorCode = resolve(status);
        if (status >= 500) {
            log.error("container error status={} traceId={}", status, TraceIds.current());
        } else {
            log.warn("container error status={} traceId={}", status, TraceIds.current());
        }
        ApiResponse<Object> body = new ApiResponse<>(errorCode.code(), errorCode.message(), null,
                TraceIds.current());
        return ResponseEntity.status(status).body(body);
    }

    /**
     * 把 HTTP 状态映射到最接近的业务码；未登记的状态回落到对应大类。
     */
    private static ErrorCode resolve(int status) {
        return switch (status) {
            case 400 -> ErrorCode.VALIDATION_FAILED;
            case 401 -> ErrorCode.ACCESS_TOKEN_MISSING;
            case 403 -> ErrorCode.FORBIDDEN;
            case 404 -> ErrorCode.RESOURCE_NOT_FOUND;
            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
            case 409 -> ErrorCode.CONCURRENT_MODIFICATION;
            case 415 -> ErrorCode.UNSUPPORTED_MEDIA_TYPE;
            case 429 -> ErrorCode.TOO_MANY_REQUESTS;
            default -> status >= 500 ? ErrorCode.SYSTEM_ERROR : ErrorCode.VALIDATION_FAILED;
        };
    }
}
