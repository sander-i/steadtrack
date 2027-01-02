// SPDX-License-Identifier: MIT
package com.steadtrack.release.domain;

import java.util.Locale;

/**
 * 联合迭代发布域共享枚举与事件类型常量集合。
 */
public final class ReleaseEnums {

    private ReleaseEnums() {
    }

    /**
     * 交付单元或冲突解决生产者类型。
     */
    public enum ProducerType {
        /** AI 自动开发/冲突解决代理。 */
        AI,
        /** 人工开发者。 */
        HUMAN;

        public static ProducerType parse(String raw) {
            return parseEnum(ProducerType.class, raw);
        }
    }

    /**
     * 风险等级枚举：遵循 {@code final_risk_level = max(rule_risk_level, suggested_risk_level)}，
     * 禁止任何执行器或 AI 代理降级。
     */
    public enum RiskLevel {
        LOW(1, "低风险"),
        MEDIUM(2, "中风险"),
        HIGH(3, "高风险");

        private final int severity;
        private final String label;

        RiskLevel(int severity, String label) {
            this.severity = severity;
            this.label = label;
        }

        public int severity() {
            return severity;
        }

        public String label() {
            return label;
        }

        /**
         * 取两个风险等级中的较高者，确保确定性规则下界永不被降级。
         *
         * @param baseline 编排器确定性规则判定的下界
         * @param candidate 外部建议或叠加评估等级（可为空）
         * @return 不可降级的最高风险等级
         */
        public static RiskLevel max(RiskLevel baseline, RiskLevel candidate) {
            RiskLevel left = baseline == null ? LOW : baseline;
            if (candidate == null) {
                return left;
            }
            return candidate.severity > left.severity ? candidate : left;
        }

        public static RiskLevel parse(String raw) {
            return parseEnum(RiskLevel.class, raw);
        }
    }

    /**
     * 发布快照回滚模式。
     */
    public enum RollbackMode {
        /** 支持标准制品回切与代码 {@code git revert} 整体回滚。 */
        STANDARD_REVERT,
        /** 含不可逆破坏性 DDL 变更，禁止盲目代码回滚，仅允许向前修复。 */
        FORWARD_FIX_ONLY;

        public static RollbackMode parse(String raw) {
            return parseEnum(RollbackMode.class, raw);
        }
    }

    /**
     * 串行发布队列基线漂移处理策略。
     */
    public enum QueueDriftPolicy {
        /** 自动基于新基线生成新 Revision 重验，无新冲突与高风险则自动继承审批推进。 */
        AUTO_REVERIFY_INHERIT,
        /** 基线一旦前进即退出发布队列，强制人工重新审批冻结。 */
        STRICT_REAPPROVE;

        public static QueueDriftPolicy parse(String raw) {
            return parseEnum(QueueDriftPolicy.class, raw);
        }
    }

    /**
     * 执行器无状态原子作业类型（与执行器 JSON Schema 契约严格对应）。
     */
    public enum ReleaseRunType {
        /** 只读链式 {@code git merge-tree} 与 L1/L2 预检。 */
        RELEASE_PRECHECK,
        /** 在独立解决分支解决冲突并运行双方验收测试。 */
        RELEASE_RESOLVE,
        /** 从干净基线派生只读集成分支、建 MR、构建不可变制品并预发验证。 */
        RELEASE_BUILD_VERIFY,
        /** 校验树哈希一致后原子合并、打 Tag、晋升制品并清理临时分支。 */
        RELEASE_PUBLISH,
        /** 基于发布快照执行制品回切与代码 {@code revert} 合入。 */
        RELEASE_ROLLBACK;

        public static ReleaseRunType parse(String raw) {
            return parseEnum(ReleaseRunType.class, raw);
        }
    }

    /**
     * 执行器运行状态。
     */
    public enum ReleaseRunStatus {
        QUEUED,
        RUNNING,
        SUCCEEDED,
        FAILED,
        CANCELED;

        public boolean isTerminal() {
            return this == SUCCEEDED || this == FAILED || this == CANCELED;
        }

        public static ReleaseRunStatus parse(String raw) {
            return parseEnum(ReleaseRunStatus.class, raw);
        }
    }

    /**
     * 清单版本内成员状态。
     */
    public enum MemberStatus {
        PENDING,
        PRECHECK_OK,
        CONFLICT,
        RESOLVING,
        RESOLVED,
        INVALIDATED,
        SOURCE_UPDATED;

        public static MemberStatus parse(String raw) {
            return parseEnum(MemberStatus.class, raw);
        }
    }

    /**
     * 冲突解决审批状态。
     */
    public enum ConflictApprovalStatus {
        NOT_REQUIRED,
        PENDING,
        APPROVED,
        REJECTED,
        INVALIDATED;

        public static ConflictApprovalStatus parse(String raw) {
            return parseEnum(ConflictApprovalStatus.class, raw);
        }
    }

    /**
     * 原子合入目标基线策略。
     */
    public enum MergeStrategy {
        NO_FF,
        SQUASH;

        public static MergeStrategy parse(String raw) {
            return parseEnum(MergeStrategy.class, raw);
        }
    }

    /**
     * 预发环境隔离策略。
     */
    public enum PreviewStrategy {
        DYNAMIC_PER_REVISION,
        SHARED_SLOT_LOCK;

        public static PreviewStrategy parse(String raw) {
            return parseEnum(PreviewStrategy.class, raw);
        }
    }

    /**
     * 待集成交付候选状态。
     */
    public enum DeliveryCandidateStatus {
        AVAILABLE,
        IN_RELEASE,
        RELEASED,
        ARCHIVED;

        public static DeliveryCandidateStatus parse(String raw) {
            return parseEnum(DeliveryCandidateStatus.class, raw);
        }
    }

    /**
     * 不可变审计事件类型常量。
     */
    public static final class ReleaseEventType {
        public static final String CANDIDATE_REGISTERED = "CANDIDATE_REGISTERED";
        public static final String CANDIDATE_SOURCE_UPDATED = "CANDIDATE_SOURCE_UPDATED";
        public static final String JI_CREATED = "JI_CREATED";
        public static final String REVISION_CREATED = "REVISION_CREATED";
        public static final String REVISION_SUPERSEDED = "REVISION_SUPERSEDED";
        public static final String MEMBERS_UPDATED = "MEMBERS_UPDATED";
        public static final String MEMBER_SYNCED = "MEMBER_SYNCED";
        public static final String MEMBER_REMOVED = "MEMBER_REMOVED";
        public static final String RESOLUTION_INVALIDATED = "RESOLUTION_INVALIDATED";
        public static final String BASE_REBASED = "BASE_REBASED";
        public static final String PRECHECK_STARTED = "PRECHECK_STARTED";
        public static final String PRECHECK_PASSED = "PRECHECK_PASSED";
        public static final String CONFLICT_DETECTED = "CONFLICT_DETECTED";
        public static final String RESOLVE_DISPATCHED = "RESOLVE_DISPATCHED";
        public static final String CONFLICT_RESOLVED = "CONFLICT_RESOLVED";
        public static final String RESOLUTION_APPROVED = "RESOLUTION_APPROVED";
        public static final String BUILD_VERIFY_STARTED = "BUILD_VERIFY_STARTED";
        public static final String BUILD_VERIFY_PASSED = "BUILD_VERIFY_PASSED";
        public static final String BUILD_VERIFY_FAILED = "BUILD_VERIFY_FAILED";
        public static final String FROZEN_AND_ENQUEUED = "FROZEN_AND_ENQUEUED";
        public static final String UNFROZEN_DEQUEUED = "UNFROZEN_DEQUEUED";
        public static final String QUEUE_DRIFT_REVERIFY = "QUEUE_DRIFT_REVERIFY";
        public static final String QUEUE_DRIFT_REJECTED = "QUEUE_DRIFT_REJECTED";
        public static final String PUBLISH_STARTED = "PUBLISH_STARTED";
        public static final String PUBLISHED = "PUBLISHED";
        public static final String PUBLISH_FAILED = "PUBLISH_FAILED";
        public static final String PUBLISH_TAG_FAILED = "PUBLISH_TAG_FAILED";
        public static final String PUBLISH_PROMOTE_FAILED = "PUBLISH_PROMOTE_FAILED";
        public static final String ROLLBACK_STARTED = "ROLLBACK_STARTED";
        public static final String ROLLED_BACK = "ROLLED_BACK";
        public static final String ROLLBACK_FAILED = "ROLLBACK_FAILED";
        public static final String CANCELED = "CANCELED";
        public static final String BRANCH_CLEANUP_SUCCEEDED = "BRANCH_CLEANUP_SUCCEEDED";
        public static final String BRANCH_CLEANUP_FAILED = "BRANCH_CLEANUP_FAILED";

        private ReleaseEventType() {
        }
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> enumType, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(enumType, raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
