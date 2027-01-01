// SPDX-License-Identifier: MIT
package com.steadtrack.ai.protocol;

import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * REGENT 方言异常处理：直接输出 {@code {"error":{"code","message"}}}，
 * 不经过平台 {@code ApiResponse} 信封与 {@code GlobalExceptionHandler}。
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RegentExceptionHandler {

    @ExceptionHandler(RegentException.class)
    public ResponseEntity<RegentErrorBody.Body> handle(RegentException ex) {
        RegentErrorCode code = ex.errorCode();
        RegentErrorBody.Body body = RegentErrorBody.of(code, ex.getMessage());
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(code.httpStatus())
                .contentType(MediaType.APPLICATION_JSON);
        if (ex.retryAfterSeconds() != null && ex.retryAfterSeconds() > 0) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.retryAfterSeconds()));
        }
        return builder.body(body);
    }
}
