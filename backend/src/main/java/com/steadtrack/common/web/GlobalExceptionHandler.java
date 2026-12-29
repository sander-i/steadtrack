// SPDX-License-Identifier: MIT
package com.steadtrack.common.web;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.metrics.SteadTrackMetrics;
import com.steadtrack.common.util.TraceIds;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 全局异常处理（架构设计 §5.4.3）：所有失败响应使用统一信封，并保持 HTTP 状态与业务码同步。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final SteadTrackMetrics metrics;

    public GlobalExceptionHandler(SteadTrackMetrics metrics) {
        this.metrics = metrics;
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Object>> handleBusiness(BusinessException ex,
            HttpServletRequest request) {
        ErrorCode errorCode = ex.getErrorCode();
        int status = ex.getHttpStatusOverride() == null
                ? errorCode.httpStatus()
                : ex.getHttpStatusOverride();
        if (status == 409) {
            // 409 集中在统一异常处理计数，避免散落到各业务分支。
            metrics.httpConflict(errorCode.code());
        }
        log.warn("biz error code={} path={} traceId={}", errorCode.code(), request.getRequestURI(),
                TraceIds.current());
        ApiResponse<Object> body = new ApiResponse<>(errorCode.code(), ex.getMessage(),
                ex.getPayload(), TraceIds.current());
        return ResponseEntity.status(status).body(body);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Object>> handleValidation(MethodArgumentNotValidException ex) {
        Map<String, String> detail = new LinkedHashMap<>();
        for (FieldError fieldError : ex.getBindingResult().getFieldErrors()) {
            detail.putIfAbsent(fieldError.getField(),
                    Objects.toString(fieldError.getDefaultMessage(), ""));
        }
        ApiResponse<Object> body = new ApiResponse<>(ErrorCode.VALIDATION_FAILED.code(),
                ErrorCode.VALIDATION_FAILED.message(), detail, TraceIds.current());
        return ResponseEntity.status(ErrorCode.VALIDATION_FAILED.httpStatus()).body(body);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Object>> handleUnreadableBody(HttpMessageNotReadableException ex) {
        log.warn("unreadable request body traceId={}", TraceIds.current());
        ApiResponse<Object> body = new ApiResponse<>(ErrorCode.REQUEST_BODY_UNREADABLE.code(),
                ErrorCode.REQUEST_BODY_UNREADABLE.message(), null, TraceIds.current());
        return ResponseEntity.status(ErrorCode.REQUEST_BODY_UNREADABLE.httpStatus()).body(body);
    }

    /**
     * 路径/查询参数类型不匹配（D-01）：{@code ?page=abc}、{@code /items/abc} 之类。
     *
     * <p>属于客户端错误，必须是 400 + 1001，不能落进兜底的 500。日志用 WARN 而非
     * ERROR：这类请求不产生告警价值，打 ERROR 会污染错误率指标。</p>
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Object>> handleTypeMismatch(
            MethodArgumentTypeMismatchException ex) {
        String name = Objects.toString(ex.getName(), "参数");
        log.warn("argument type mismatch name={} value={} traceId={}", name, ex.getValue(),
                TraceIds.current());
        Map<String, String> detail = new LinkedHashMap<>();
        detail.put(name, "类型不匹配");
        ApiResponse<Object> body = new ApiResponse<>(ErrorCode.VALIDATION_FAILED.code(),
                "参数 " + name + " 类型不匹配", detail, TraceIds.current());
        return ResponseEntity.status(ErrorCode.VALIDATION_FAILED.httpStatus()).body(body);
    }

    /**
     * 缺少必填查询参数（D-01）：Spring 6 抛的是 {@code MissingServletRequestParameterException}。
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiResponse<Object>> handleMissingParameter(
            MissingServletRequestParameterException ex) {
        log.warn("missing request parameter name={} traceId={}", ex.getParameterName(),
                TraceIds.current());
        Map<String, String> detail = new LinkedHashMap<>();
        detail.put(ex.getParameterName(), "必填参数缺失");
        ApiResponse<Object> body = new ApiResponse<>(ErrorCode.VALIDATION_FAILED.code(),
                "缺少必填参数 " + ex.getParameterName(), detail, TraceIds.current());
        return ResponseEntity.status(ErrorCode.VALIDATION_FAILED.httpStatus()).body(body);
    }

    /**
     * 不支持的 Content-Type（D-02）：{@code ErrorCode.UNSUPPORTED_MEDIA_TYPE} 此前已登记但从未使用。
     */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiResponse<Object>> handleMediaTypeNotSupported(
            HttpMediaTypeNotSupportedException ex) {
        log.warn("unsupported media type contentType={} traceId={}", ex.getContentType(),
                TraceIds.current());
        ApiResponse<Object> body = new ApiResponse<>(ErrorCode.UNSUPPORTED_MEDIA_TYPE.code(),
                ErrorCode.UNSUPPORTED_MEDIA_TYPE.message(), null, TraceIds.current());
        return ResponseEntity.status(ErrorCode.UNSUPPORTED_MEDIA_TYPE.httpStatus()).body(body);
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Object>> handleAccessDenied(AccessDeniedException ex) {
        ApiResponse<Object> body = new ApiResponse<>(ErrorCode.FORBIDDEN.code(),
                ErrorCode.FORBIDDEN.message(), null, TraceIds.current());
        return ResponseEntity.status(ErrorCode.FORBIDDEN.httpStatus()).body(body);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Object>> handleNoResource(NoResourceFoundException ex) {
        ApiResponse<Object> body = new ApiResponse<>(ErrorCode.RESOURCE_NOT_FOUND.code(),
                ErrorCode.RESOURCE_NOT_FOUND.message(), null, TraceIds.current());
        return ResponseEntity.status(ErrorCode.RESOURCE_NOT_FOUND.httpStatus()).body(body);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Object>> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex) {
        ApiResponse<Object> body = new ApiResponse<>(ErrorCode.METHOD_NOT_ALLOWED.code(),
                ErrorCode.METHOD_NOT_ALLOWED.message(), null, TraceIds.current());
        return ResponseEntity.status(ErrorCode.METHOD_NOT_ALLOWED.httpStatus()).body(body);
    }

    /**
     * 异步请求超时属于容器层异常，必须继续向上传递，不能让兜底 handler 转成 1000。
     */
    @ExceptionHandler(AsyncRequestTimeoutException.class)
    public void handleAsyncRequestTimeout(AsyncRequestTimeoutException ex)
            throws AsyncRequestTimeoutException {
        throw ex;
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Object>> handleOther(Exception ex) {
        log.error("unhandled error traceId={}", TraceIds.current(), ex);
        ApiResponse<Object> body = new ApiResponse<>(ErrorCode.SYSTEM_ERROR.code(),
                ErrorCode.SYSTEM_ERROR.message(), null, TraceIds.current());
        return ResponseEntity.status(ErrorCode.SYSTEM_ERROR.httpStatus()).body(body);
    }
}