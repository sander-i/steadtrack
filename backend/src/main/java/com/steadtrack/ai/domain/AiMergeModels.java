// SPDX-License-Identifier: MIT
package com.steadtrack.ai.domain;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * AI 合并集领域模型（STEADTRACK-99）。均为可变 POJO，供仓库层映射与服务层状态机更新。
 */
public final class AiMergeModels {

    private AiMergeModels() {
    }

    /** 合并集状态常量（与 V26 CHECK 约束一致）。 */
    public static final class SetStatus {
        public static final String INTEGRATING = "INTEGRATING";
        public static final String NEEDS_RESOLUTION = "NEEDS_RESOLUTION";
        public static final String VERIFYING = "VERIFYING";
        public static final String WAITING_HUMAN = "WAITING_HUMAN";
        public static final String WAITING_APPROVAL = "WAITING_APPROVAL";
        public static final String READY = "READY";
        public static final String MERGING = "MERGING";
        public static final String MERGED = "MERGED";
        public static final String FAILED = "FAILED";
        public static final String SUPERSEDED = "SUPERSEDED";
        public static final String CANCELED = "CANCELED";

        private SetStatus() {
        }

        /** 仍占用活动所有权/仍可推进的状态。 */
        public static boolean isActive(String status) {
            return !(MERGED.equals(status) || FAILED.equals(status)
                    || SUPERSEDED.equals(status) || CANCELED.equals(status));
        }
    }

    /** 成员类型常量。 */
    public static final class MemberType {
        public static final String TASK = "TASK";
        public static final String SET = "SET";

        private MemberType() {
        }
    }

    /** 成员合并状态常量。 */
    public static final class MemberStatus {
        public static final String PENDING = "PENDING";
        public static final String MERGING = "MERGING";
        public static final String MERGED = "MERGED";
        public static final String CONFLICT = "CONFLICT";
        public static final String RESOLVED = "RESOLVED";
        public static final String FAILED = "FAILED";

        private MemberStatus() {
        }

        public static boolean isUnfinished(String status) {
            return !(MERGED.equals(status) || RESOLVED.equals(status));
        }
    }

    /** 验证状态常量。 */
    public static final class TestStatus {
        public static final String PENDING = "PENDING";
        public static final String RUNNING = "RUNNING";
        public static final String PASSED = "PASSED";
        public static final String FAILED = "FAILED";
        public static final String SKIPPED = "SKIPPED";

        private TestStatus() {
        }
    }

    /** 运行类型常量。 */
    public static final class RunType {
        public static final String SET_INTEGRATE = "SET_INTEGRATE";
        public static final String SET_RESOLVE = "SET_RESOLVE";

        private RunType() {
        }
    }

    /** 运行状态常量。 */
    public static final class RunStatus {
        public static final String QUEUED = "QUEUED";
        public static final String RUNNING = "RUNNING";
        public static final String SUCCEEDED = "SUCCEEDED";
        public static final String FAILED = "FAILED";
        public static final String CANCELED = "CANCELED";

        private RunStatus() {
        }

        public static boolean isTerminal(String status) {
            return SUCCEEDED.equals(status) || FAILED.equals(status) || CANCELED.equals(status);
        }
    }

    /** 事件类型常量（varchar 48，无 DB CHECK）。 */
    public static final class EventTypes {
        public static final String SET_CREATED = "SET_CREATED";
        public static final String MEMBER_MERGE_STARTED = "MEMBER_MERGE_STARTED";
        public static final String MEMBER_MERGED = "MEMBER_MERGED";
        public static final String CONFLICT_DETECTED = "CONFLICT_DETECTED";
        public static final String AI_RESOLVE_STARTED = "AI_RESOLVE_STARTED";
        public static final String RESOLVED = "RESOLVED";
        public static final String RESOLVE_FAILED = "RESOLVE_FAILED";
        public static final String HUMAN_RESOLVE_CONTINUE = "HUMAN_RESOLVE_CONTINUE";
        public static final String SET_VERIFYING = "SET_VERIFYING";
        public static final String SET_TEST_PASSED = "SET_TEST_PASSED";
        public static final String SET_TEST_FAILED = "SET_TEST_FAILED";
        public static final String SET_APPROVED = "SET_APPROVED";
        public static final String SET_MERGE_STARTED = "SET_MERGE_STARTED";
        public static final String SET_MERGE_FAILED = "SET_MERGE_FAILED";
        public static final String SET_MERGED = "SET_MERGED";
        public static final String SET_SUPERSEDED = "SET_SUPERSEDED";
        public static final String SET_CANCELED = "SET_CANCELED";
        public static final String SET_RETRY = "SET_RETRY";
        public static final String SET_BASE_SYNCED = "SET_BASE_SYNCED";
        public static final String SET_REFRESH_CREATED = "SET_REFRESH_CREATED";
        public static final String SET_RELEASE_CONFLICT = "SET_RELEASE_CONFLICT";
        public static final String SET_WAITING_HUMAN = "SET_WAITING_HUMAN";
        public static final String SET_WAITING_APPROVAL = "SET_WAITING_APPROVAL";
        public static final String SET_READY = "SET_READY";

        private EventTypes() {
        }
    }

    /** 合并集运行模式常量（SET_INTEGRATE payload.mode）。 */
    public static final class IntegrateMode {
        public static final String INITIAL = "INITIAL";
        public static final String CONTINUE = "CONTINUE";
        public static final String VERIFY = "VERIFY";
        public static final String SYNC_BASE = "SYNC_BASE";

        private IntegrateMode() {
        }
    }

    /** 合并集实体：映射 ai_merge_set 行，并附带 projectKey/members/events 只读补充字段。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class MergeSet {
        private long id;
        private long projectId;
        private String baseBranch;
        private String baseSha;
        private String branchName;
        private String headSha;
        private String status;
        private Long parentSetId;
        private Long createdFromJobId;
        private Long mrIid;
        private String mrUrl;
        private boolean approvalRequired = true;
        private boolean approvalGranted;
        private String approvalSha;
        private Long approvedBy;
        private OffsetDateTime approvedAt;
        private String approvalNote;
        private String testStatus = TestStatus.PENDING;
        private String testHeadSha;
        private int conflictAttempts;
        private Long supersededBySetId;
        private String failureReason;
        private boolean autoMerge;
        private String dedupeKey;
        private String idempotencyKey;
        private long version;
        private Long createdBy;
        private OffsetDateTime createdAt;
        private OffsetDateTime updatedAt;
        private OffsetDateTime mergedAt;

        // 派生补充字段（非表列）
        private String projectKey;
        private List<Member> members = new ArrayList<>();
        private List<Event> events = new ArrayList<>();
        private boolean baseMoved;

        public String getSetKey() {
            return "MS-" + id;
        }

        public boolean isActive() {
            return SetStatus.isActive(status);
        }

        public void addMember(Member member) {
            if (members == null) {
                members = new ArrayList<>();
            }
            member.setSetId(id);
            members.add(member);
        }

        public void addEvent(Event event) {
            if (events == null) {
                events = new ArrayList<>();
            }
            event.setSetId(id);
            events.add(event);
        }
    }

    /** 合并集成员实体：映射 ai_merge_set_member 行，并附带 itemKey/itemTitle/childSet* 只读补充字段。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class Member {
        private long id;
        private long setId;
        private String memberType;
        private Long taskItemId;
        private Long releaseJobId;
        private Long childSetId;
        private String sourceBranch;
        private String sourceSha;
        private int mergeOrder;
        private String mergeStatus = MemberStatus.PENDING;
        private String mergeCommitSha;
        private List<String> conflictFiles = new ArrayList<>();
        private int resolutionAttempts;
        private String resolvedBy;
        private OffsetDateTime resolvedAt;
        private String resolutionCommitSha;
        private boolean active = true;
        private OffsetDateTime createdAt;
        private OffsetDateTime updatedAt;

        // 派生补充字段（非表列）
        private String itemKey;
        private String itemTitle;
        private String childSetStatus;
        private String childSetHeadSha;

        public boolean isTask() {
            return MemberType.TASK.equals(memberType);
        }

        public boolean isSetMember() {
            return MemberType.SET.equals(memberType);
        }

        /** 展示引用：TASK STEADTRACK-12 或 SET MS-3。 */
        public String getMemberRef() {
            if (isTask()) {
                return "TASK " + (itemKey != null ? itemKey : String.valueOf(taskItemId));
            }
            return "SET MS-" + childSetId;
        }
    }

    /** 合并集事件实体：映射 ai_merge_set_event 行。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class Event {
        private long id;
        private long setId;
        private Long projectId;
        private int seq;
        private String eventType;
        private Long memberId;
        private String message;
        private Map<String, Object> data = new LinkedHashMap<>();
        private OffsetDateTime createdAt;
    }

    /** 合并集运行实体：映射 ai_merge_set_run 行。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class Run {
        private long id;
        private long setId;
        private long projectId;
        private String runType;
        private String status;
        private int attempt = 1;
        private Map<String, Object> payload = new LinkedHashMap<>();
        private Map<String, Object> result = new LinkedHashMap<>();
        private String errorCode;
        private String errorMessage;
        private String leaseOwner;
        private OffsetDateTime leaseExpiresAt;
        private OffsetDateTime heartbeatAt;
        private boolean cancelRequested;
        private String idempotencyKey;
        private OffsetDateTime createdAt;
        private OffsetDateTime updatedAt;
        private OffsetDateTime startedAt;
        private OffsetDateTime finishedAt;
    }
}
