// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import lombok.Getter;

/**
 * 创建工作项请求（FR-ITEM-01 / FR-ITEM-04）。
 *
 * <p>刻意用 POJO 而非 record：{@code severity / affectedScope / fixVersion}
 * 需要区分「未出现」与「显式 null」。非 BUG 类型只要这三个字段中任一出现
 * （即使值为 null）就返回 4010。</p>
 *
 * <p>字段校验（trim、长度、枚举、日期先后等）在服务层完成，错误码统一走 1001/4010。</p>
 */
@Getter
@JsonIgnoreProperties({"severityPresent", "affectedScopePresent", "fixVersionPresent"})
public class WorkItemCreateRequest {

    private String type;

    private String title;

    private String description;

    private Long assigneeId;

    /** 所属迭代，可空（M3-2 I-03）；必须属于同一项目（否则 3017）。 */
    private Long iterationId;

    /** 关联里程碑，可空（M3-2 I-03）；与迭代独立，必须属于同一项目（否则 3017）。 */
    private Long milestoneId;

    private String priority;

    private String module;

    private List<String> labels;

    private LocalDate startDate;

    private LocalDate dueDate;

    private BigDecimal estimateHours;

    private String severity;

    private boolean severityPresent;

    private String affectedScope;

    private boolean affectedScopePresent;

    private String fixVersion;

    private boolean fixVersionPresent;

    public void setType(String type) {
        this.type = type;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public void setAssigneeId(Long assigneeId) {
        this.assigneeId = assigneeId;
    }

    public void setIterationId(Long iterationId) {
        this.iterationId = iterationId;
    }

    public void setMilestoneId(Long milestoneId) {
        this.milestoneId = milestoneId;
    }

    public void setPriority(String priority) {
        this.priority = priority;
    }

    public void setModule(String module) {
        this.module = module;
    }

    public void setLabels(List<String> labels) {
        this.labels = labels;
    }

    public void setStartDate(LocalDate startDate) {
        this.startDate = startDate;
    }

    public void setDueDate(LocalDate dueDate) {
        this.dueDate = dueDate;
    }

    public void setEstimateHours(BigDecimal estimateHours) {
        this.estimateHours = estimateHours;
    }

    public void setSeverity(String severity) {
        this.severity = severity;
        this.severityPresent = true;
    }

    public void setAffectedScope(String affectedScope) {
        this.affectedScope = affectedScope;
        this.affectedScopePresent = true;
    }

    public void setFixVersion(String fixVersion) {
        this.fixVersion = fixVersion;
        this.fixVersionPresent = true;
    }
}