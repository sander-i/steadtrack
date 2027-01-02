// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.LinkedHashSet;
import java.util.Set;
import lombok.Getter;

/**
 * 批量操作请求（FR-ITEM-08）。
 *
 * @param projectKey 项目 key（所有 itemKeys 必须属于该项目）
 * @param itemKeys   工作项编号，1–100 条
 * @param changes    变更字段（至少一个，且只允许 stateId / assigneeId / priority）
 */
public record BatchRequest(String projectKey, java.util.List<String> itemKeys,
        BatchChanges changes) {

    /**
     * 批量变更字段。present 语义与 PATCH 一致：
     * 未出现 = 不改；出现且 null = 清空（仅 assigneeId 支持清空）。
     */
    @Getter
    @JsonIgnoreProperties({"stateIdPresent", "assigneeIdPresent", "priorityPresent", "empty",
            "unknownFields"})
    public static class BatchChanges {

        private Long stateId;

        private boolean stateIdPresent;

        private Long assigneeId;

        private boolean assigneeIdPresent;

        private String priority;

        private boolean priorityPresent;

        /** 请求中出现但未登记的字段（拒绝，1001）。 */
        private final Set<String> unknownFields = new LinkedHashSet<>();

        public void setStateId(Long stateId) {
            this.stateId = stateId;
            this.stateIdPresent = true;
        }

        public void setAssigneeId(Long assigneeId) {
            this.assigneeId = assigneeId;
            this.assigneeIdPresent = true;
        }

        public void setPriority(String priority) {
            this.priority = priority;
            this.priorityPresent = true;
        }

        @JsonAnySetter
        public void unknown(String name, Object value) {
            unknownFields.add(name);
        }

        /**
         * 一个可变更字段都没出现。
         */
        public boolean isEmpty() {
            return !stateIdPresent && !assigneeIdPresent && !priorityPresent;
        }
    }
}