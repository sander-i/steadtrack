// SPDX-License-Identifier: MIT
package com.steadtrack.ai.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;

/** REGENT 方言错误体 {@code {"error":{"code":"","message":""}}}。 */
public final class RegentErrorBody {

    private RegentErrorBody() {
    }

    public record ErrorDetail(String code, String message) {
    }

    public record Body(ErrorDetail error) {
    }

    public static Body of(RegentErrorCode code, String message) {
        return new Body(new ErrorDetail(code.name(),
                message == null || message.isBlank() ? code.defaultMessage() : message));
    }

    public static Map<String, Object> asMap(RegentErrorCode code, String message) {
        return Map.of("error", Map.of("code", code.name(),
                "message", message == null || message.isBlank()
                        ? code.defaultMessage() : message));
    }

    /** 供序列化时忽略 null 字段的简化视图。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Response(ErrorDetail error) {
    }
}
