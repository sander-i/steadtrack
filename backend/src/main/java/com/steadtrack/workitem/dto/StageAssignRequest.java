// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import lombok.Getter;
import lombok.Setter;

/**
 * 批量指派阶段成员请求（POST .../{stage}/assignments）。
 *
 * <p>{@code userIds} 元素按字符串接收（全局 Long→String 约定），服务层解析为
 * 用户 ID 并去重；整批原子校验。</p>
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class StageAssignRequest {

    private List<String> userIds;
}
