// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 创建项目（FR-PROJ-01）。
 *
 * <p><b>默认状态：</b>项目创建成功后，服务端在同一事务内自动插入 4 个默认状态 —
 * 待办（todo，sort 10）、进行中（doing，20）、已完成（done，30）、已取消（canceled，40）。
 * 这样满足 FR-PROJ-03「每项目至少 1 个 done 类别状态」，前端无需额外配置即可建任务。
 * 请求体不需要传状态。</p>
 *
 * <p>{@code key} 的格式在服务层校验（非法返回 3004），不使用 Bean Validation 的
 * {@code @Pattern}，避免变成通用 1001。</p>
 *
 * @param key         项目 key，2–10 位大写字母，全局唯一
 * @param name        项目名称
 * @param description 项目描述，可空
 * @param ownerId     负责人用户 ID；缺省为当前系统管理员
 */
public record ProjectCreateRequest(
        @NotBlank(message = "项目 key 不能为空") String key,

        @NotBlank(message = "项目名称不能为空")
        @Size(max = 128, message = "项目名称过长")
        String name,

        String description,

        Long ownerId) {
}
