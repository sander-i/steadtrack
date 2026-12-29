// SPDX-License-Identifier: MIT
package com.steadtrack.apitoken.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * 创建 API 令牌。
 *
 * @param name          用途名称
 * @param scopes        勾选的权限范围码（见 {@code ApiTokenScope}）
 * @param expiresInDays 有效天数；缺省 90，范围 1–365
 */
public record ApiTokenCreateRequest(
        @NotBlank(message = "令牌名称不能为空")
        @Size(max = 64, message = "令牌名称过长")
        String name,

        @NotEmpty(message = "至少选择一个 API 权限")
        @Size(max = 16, message = "权限数量超限")
        List<String> scopes,

        @Min(value = 1, message = "有效期至少 1 天")
        @Max(value = 365, message = "有效期最多 365 天")
        Integer expiresInDays) {
}
