// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import lombok.Getter;

/**
 * 编辑工作项请求（PATCH，FR-ITEM-02/03/04）。
 *
 * <p><b>部分更新语义</b>：字段「未出现」= 不改；「出现且为 null」= 清空
 * （仅允许可空字段）。因此每个字段都有显式的 {@code xxxPresent} 标记，
 * 由 setter 置位——不能用「值为 null」判断字段是否出现。</p>
 *
 * <p>{@code type} 不可修改：请求中出现也会被忽略（无对应属性）。</p>
 */
@Getter
@JsonIgnoreProperties({
        "titlePresent", "descriptionPresent", "stateIdPresent", "priorityPresent",
        "severityPresent", "affectedScopePresent", "fixVersionPresent", "assigneeIdPresent",
        "modulePresent", "labelsPresent", "estimateHoursPresent", "startDatePresent",
        "dueDatePresent", "parentIdPresent", "iterationIdPresent", "milestoneIdPresent",
        "empty"})
public class WorkItemPatchRequest {

    private String title;

    private boolean titlePresent;

    private String description;

    private boolean descriptionPresent;

    private Long stateId;

    private boolean stateIdPresent;

    private String priority;

    private boolean priorityPresent;

    private String severity;

    private boolean severityPresent;

    private String affectedScope;

    private boolean affectedScopePresent;

    private String fixVersion;

    private boolean fixVersionPresent;

    private Long assigneeId;

    private boolean assigneeIdPresent;

    private String module;

    private boolean modulePresent;

    private List<String> labels;

    private boolean labelsPresent;

    private BigDecimal estimateHours;

    private boolean estimateHoursPresent;

    private LocalDate startDate;

    private boolean startDatePresent;

    private LocalDate dueDate;

    private boolean dueDatePresent;

    /** 父项 ID；出现且为 null = 脱离父项（P4，FR-ITEM-05）。 */
    private Long parentId;

    private boolean parentIdPresent;

    /** 所属迭代；出现且为 null = 清空归属（M3-2 I-03）。 */
    private Long iterationId;

    private boolean iterationIdPresent;

    /** 关联里程碑；出现且为 null = 清空关联（M3-2 I-03）。 */
    private Long milestoneId;

    private boolean milestoneIdPresent;

    public void setTitle(String title) {
        this.title = title;
        this.titlePresent = true;
    }

    public void setDescription(String description) {
        this.description = description;
        this.descriptionPresent = true;
    }

    public void setStateId(Long stateId) {
        this.stateId = stateId;
        this.stateIdPresent = true;
    }

    public void setPriority(String priority) {
        this.priority = priority;
        this.priorityPresent = true;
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

    public void setAssigneeId(Long assigneeId) {
        this.assigneeId = assigneeId;
        this.assigneeIdPresent = true;
    }

    public void setModule(String module) {
        this.module = module;
        this.modulePresent = true;
    }

    public void setLabels(List<String> labels) {
        this.labels = labels;
        this.labelsPresent = true;
    }

    public void setEstimateHours(BigDecimal estimateHours) {
        this.estimateHours = estimateHours;
        this.estimateHoursPresent = true;
    }

    public void setStartDate(LocalDate startDate) {
        this.startDate = startDate;
        this.startDatePresent = true;
    }

    public void setDueDate(LocalDate dueDate) {
        this.dueDate = dueDate;
        this.dueDatePresent = true;
    }

    public void setParentId(Long parentId) {
        this.parentId = parentId;
        this.parentIdPresent = true;
    }

    public void setIterationId(Long iterationId) {
        this.iterationId = iterationId;
        this.iterationIdPresent = true;
    }

    public void setMilestoneId(Long milestoneId) {
        this.milestoneId = milestoneId;
        this.milestoneIdPresent = true;
    }

    /**
     * 是否一个字段都没出现（空对象 → 返回当前项，不升版本）。
     */
    public boolean isEmpty() {
        return !titlePresent && !descriptionPresent && !stateIdPresent && !priorityPresent
                && !severityPresent && !affectedScopePresent && !fixVersionPresent
                && !assigneeIdPresent && !modulePresent && !labelsPresent
                && !estimateHoursPresent && !startDatePresent && !dueDatePresent
                && !parentIdPresent && !iterationIdPresent && !milestoneIdPresent;
    }
}