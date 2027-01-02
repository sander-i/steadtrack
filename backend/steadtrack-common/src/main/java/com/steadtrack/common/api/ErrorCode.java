// SPDX-License-Identifier: MIT
package com.steadtrack.common.api;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 业务错误码（架构设计 §5.4.2）。
 *
 * <p>规则：4 位数字，首位表模块；{@code 0} 表示成功。新增码必须先登记再使用，
 * 禁止复用已废弃码。每个错误码同时携带应返回的 HTTP 状态。</p>
 */
public enum ErrorCode {

    // ------------------------------------------------------------------
    // 0 / 1xxx 通用、校验、系统
    // ------------------------------------------------------------------
    SUCCESS(0, 200, "ok"),
    SYSTEM_ERROR(1000, 500, "系统内部错误"),
    VALIDATION_FAILED(1001, 400, "参数校验失败"),
    REQUEST_BODY_UNREADABLE(1002, 400, "请求体不可解析"),
    RESOURCE_NOT_FOUND(1003, 404, "资源不存在"),
    METHOD_NOT_ALLOWED(1004, 405, "方法不允许"),
    TOO_MANY_REQUESTS(1005, 429, "请求频率过高"),
    UNSUPPORTED_MEDIA_TYPE(1006, 415, "不支持的内容类型"),
    SERVICE_UNAVAILABLE(1007, 503, "服务不可用"),
    DATABASE_CONSTRAINT_VIOLATION(1010, 409, "数据库约束冲突"),
    CONCURRENT_MODIFICATION(1011, 409, "并发修改冲突"),

    // ------------------------------------------------------------------
    // 2xxx 认证 / 用户
    // ------------------------------------------------------------------
    BAD_CREDENTIALS(2001, 401, "用户名或密码错误"),
    ACCOUNT_DISABLED(2002, 403, "账号已停用"),
    ACCOUNT_LOCKED(2003, 423, "账号锁定中"),
    ACCESS_TOKEN_MISSING(2004, 401, "access token 缺失"),
    ACCESS_TOKEN_INVALID(2005, 401, "access token 无效/过期"),
    REFRESH_TOKEN_INVALID(2006, 401, "refresh token 无效"),
    REFRESH_TOKEN_REVOKED(2007, 401, "refresh token 已吊销"),
    REFRESH_TOKEN_REUSE_DETECTED(2008, 401, "refresh token 复用检测命中"),
    FORBIDDEN(2009, 403, "无权限"),
    USERNAME_EXISTS(2010, 409, "用户名已存在"),
    ACCESS_TOKEN_REVOKED(2011, 401, "access token 已吊销"),
    API_TOKEN_INVALID(2012, 401, "API 令牌无效/已过期/已吊销"),
    API_TOKEN_SCOPE_INSUFFICIENT(2013, 403, "API 令牌权限不足"),
    API_TOKEN_NOT_FOUND(2014, 404, "API 令牌不存在"),
    USER_NOT_FOUND(2020, 404, "用户不存在"),
    CANNOT_DISABLE_SELF(2021, 409, "不能停用自己"),
    LAST_ADMIN_PROTECTED(2022, 409, "最后一个系统管理员不可停用"),

    // ------------------------------------------------------------------
    // 3xxx 项目 / 成员 / 状态
    // ------------------------------------------------------------------
    PROJECT_NOT_FOUND(3001, 404, "项目不存在"),
    PROJECT_KEY_DUPLICATE(3002, 409, "项目 key 重复"),
    PROJECT_ARCHIVED(3003, 409, "项目已归档（只读）"),
    PROJECT_KEY_INVALID(3004, 400, "项目 key 格式非法"),
    NOT_PROJECT_MEMBER(3010, 403, "非项目成员"),
    PROJECT_ROLE_INSUFFICIENT(3011, 403, "项目角色不足"),
    CANNOT_REMOVE_OWNER(3012, 409, "不能移除项目负责人"),
    MEMBER_EXISTS(3013, 409, "成员已存在"),
    STATE_NOT_FOUND(3020, 404, "状态不存在"),
    STATE_CATEGORY_INVALID(3021, 400, "状态类别非法"),
    LAST_DONE_STATE_REQUIRED(3022, 409, "项目至少保留一个 done 类别状态"),
    STATE_IN_USE(3023, 409, "状态仍被工作项引用，不可删除"),
    STATE_CATEGORY_IMMUTABLE(3024, 409, "状态 category 不可修改"),
    STATE_VERIFICATION_CONFLICT(3025, 409, "项目已存在启用中的验收状态"),
    ITERATION_NAME_DUPLICATE(3014, 409, "迭代/里程碑名称重复"),
    ITERATION_ACTIVE_CONFLICT(3015, 409, "项目已有进行中的迭代"),
    ITERATION_IN_USE(3016, 409, "迭代/里程碑仍被工作项引用"),
    ITERATION_PROJECT_MISMATCH(3017, 400, "迭代/里程碑不属于该项目"),
    WORKLOG_NOT_FOUND(3030, 404, "工时记录不存在"),
    WORKLOG_NOT_OWNER(3031, 403, "非本人工时不可编辑"),
    WORKLOG_DATE_FUTURE(3032, 400, "工时日期不能晚于今天"),

    // ------------------------------------------------------------------
    // 4xxx 工作项 / 事件 / 评论
    // ------------------------------------------------------------------
    WORK_ITEM_NOT_FOUND(4001, 404, "工作项不存在"),
    WORK_ITEM_DELETED(4002, 404, "工作项已删除"),
    VERSION_CONFLICT(4003, 409, "版本冲突"),
    IF_MATCH_REQUIRED(4004, 428, "缺少 If-Match"),
    IF_MATCH_INVALID(4005, 400, "If-Match 格式非法"),
    INVALID_STATE_TRANSITION(4006, 409, "非法状态流转"),
    INVALID_PARENT_TYPE(4007, 400, "父项类型不合法"),
    PARENT_CHILD_CYCLE(4008, 400, "父子循环引用"),
    CHILD_LIMIT_EXCEEDED(4009, 400, "子项数量超限"),
    TYPE_FIELD_MISMATCH(4010, 400, "类型特有字段不匹配"),
    SELF_VERIFICATION_FORBIDDEN(4011, 403, "修复人不能自验"),
    VERIFICATION_NOT_PENDING(4012, 409, "工作项不在待验证状态"),
    VERIFICATION_TYPE_MISMATCH(4013, 400, "仅 BUG 支持验收"),
    VERIFICATION_TARGET_STATE_MISSING(4014, 409, "项目缺少可用的验收目标状态"),
    COMMENT_NOT_FOUND(4020, 404, "评论不存在"),
    COMMENT_EDIT_EXPIRED(4021, 409, "评论编辑超时"),
    COMMENT_NOT_AUTHOR(4022, 403, "非评论作者不可编辑"),
    BATCH_LIMIT_EXCEEDED(4030, 400, "批量操作超过 100 条"),
    BATCH_PARTIAL_FAILURE(4031, 200, "批量操作部分失败"),

    // ------------------------------------------------------------------
    // 5xxx 统计 / 导出
    // ------------------------------------------------------------------
    STATS_RANGE_INVALID(5001, 400, "统计区间非法"),
    STATS_YEAR_OUT_OF_RANGE(5002, 400, "年份超出范围"),
    STATS_PROJECT_REQUIRED(5003, 400, "项目未指定（多项目必填）"),
    EXPORT_NO_DATA(5010, 400, "导出数据量为 0"),
    EXPORT_LIMIT_EXCEEDED(5011, 400, "导出超过上限"),
    EXPORT_TYPE_UNSUPPORTED(5012, 400, "导出类型不支持"),
    STATS_REBUILD_RUNNING(5020, 409, "统计重建任务正在运行"),

    // ------------------------------------------------------------------
    // 6xxx 站内通知（M3 §4.8）
    // ------------------------------------------------------------------
    NOTIFICATION_NOT_FOUND(6001, 404, "通知不存在"),
    NOTIFICATION_NOT_OWNER(6002, 403, "非本人通知"),
    NOTIFICATION_TYPE_INVALID(6003, 400, "通知类型非法"),

    // ------------------------------------------------------------------
    // 7xxx AI 自动化（STEADTRACK-31）
    // ------------------------------------------------------------------
    AI_DISABLED(7001, 403, "AI 自动化未启用"),
    AI_PRECHECK_BLOCKED(7002, 409, "前置检查未通过"),
    AI_TRIGGER_NOT_ALLOWED(7003, 409, "当前工作项状态或类型不允许触发 AI 自动化"),
    AI_JOB_ACTIVE(7004, 409, "已有进行中的 AI 任务"),
    AI_PERMISSION_DENIED(7005, 403, "无权限配置或触发 AI 自动化"),
    AI_STAGE_DISABLED(7006, 409, "AI 阶段未启用"),
    AI_EXECUTOR_UNAVAILABLE(7007, 503, "执行器不可用或离线"),
    AI_JOB_STATE_CONFLICT(7008, 409, "当前任务状态不允许该操作"),
    AI_RELEASE_APPROVAL_REQUIRED(7009, 409, "发布审批未确认"),
    AI_CONFIG_VERSION_CONFLICT(7010, 409, "AI 配置版本冲突"),

    // ------------------------------------------------------------------
    // 8xxx 阶段工时与阶段任务分配（STEADTRACK-32）
    // ------------------------------------------------------------------
    STAGE_EFFORT_TYPE_UNSUPPORTED(8001, 400, "当前工作项类型不支持阶段工时"),
    STAGE_EFFORT_STAGE_INVALID(8002, 400, "阶段枚举非法"),
    STAGE_EFFORT_HOURS_INVALID(8003, 400, "工时数值非法"),
    STAGE_EFFORT_FORBIDDEN(8004, 403, "无权限操作阶段指派或工时"),
    STAGE_EFFORT_AI_READONLY(8005, 403, "AI 阶段工时由系统自动统计，不可手工修改/移除"),
    STAGE_EFFORT_VERSION_CONFLICT(8006, 409, "阶段工时版本冲突"),
    STAGE_EFFORT_ASSIGNEE_INVALID(8007, 400, "被指派人不存在或不是项目成员"),
    STAGE_EFFORT_NOT_ASSIGNED(8008, 409, "该成员尚未被指派到当前阶段"),
    STAGE_EFFORT_ESTIMATE_DERIVED(8009, 400, "REQUIREMENT 的预估工时由阶段工时自动汇总，不允许直接修改"),

    // ------------------------------------------------------------------
    // 9xxx 联合迭代发布（Release Orchestration）
    // ------------------------------------------------------------------
    RELEASE_NOT_FOUND(9001, 404, "联合迭代集不存在"),
    RELEASE_REVISION_NOT_FOUND(9002, 404, "发布清单版本不存在"),
    RELEASE_MEMBER_OWNERSHIP_CONFLICT(9003, 409, "工作项已属于其他活跃联合迭代集"),
    RELEASE_MEMBER_NOT_FOUND(9004, 404, "联合迭代集成员不存在"),
    RELEASE_CANDIDATE_NOT_FOUND(9005, 404, "待集成交付候选不存在"),
    RELEASE_INVALID_STATE(9006, 409, "当前联合迭代集或清单版本状态不允许该操作"),
    RELEASE_BASE_SHA_DRIFT(9007, 409, "目标基线分支已前进，请先拉齐基线或重新验证"),
    RELEASE_TREE_SHA_MISMATCH(9008, 409, "发布提交树哈希与已验证树哈希不一致"),
    RELEASE_CONFLICT_UNRESOLVED(9009, 409, "存在未解决或依赖已失效的成员冲突"),
    RELEASE_HIGH_RISK_APPROVAL_REQUIRED(9010, 409, "存在未批准的高风险冲突解决记录"),
    RELEASE_RISK_DOWNGRADE_FORBIDDEN(9011, 400, "禁止降低确定性风险等级"),
    RELEASE_APPROVAL_REQUIRED(9012, 409, "当前发布需要人工冻结审批"),
    RELEASE_QUEUE_LOCK_BUSY(9013, 409, "目标分支发布队列正在发布中"),
    RELEASE_ROLLBACK_FORWARD_FIX_ONLY(9014, 409, "该发布含不可逆变更，仅支持向前修复"),
    RELEASE_SNAPSHOT_NOT_FOUND(9015, 404, "发布快照不存在"),
    RELEASE_POLICY_VERSION_CONFLICT(9016, 409, "项目发布策略版本冲突"),
    RELEASE_RUN_NOT_FOUND(9017, 404, "发布执行作业不存在"),
    RELEASE_RUN_LEASE_CONFLICT(9018, 409, "发布执行作业租约冲突或已失效"),
    RELEASE_FORBIDDEN(9019, 403, "无权限执行该发布编排操作"),
    RELEASE_GITLAB_ERROR(9020, 502, "GitLab 发布网关调用失败"),
    RELEASE_BRANCH_PROTECTED(9021, 403, "禁止向受保护分支写入"),
    RELEASE_ARTIFACT_PROMOTION_FAILED(9022, 502, "制品晋升失败或未配置晋升适配器"),

    // ------------------------------------------------------------------
    // 10xxx 集成治理与 Provider 插件
    // ------------------------------------------------------------------
    INTEGRATION_CONNECTION_NOT_FOUND(10001, 404, "集成连接不存在"),
    PROVIDER_UNSUPPORTED(10002, 400, "未找到匹配的集成插件"),
    CREDENTIAL_DECRYPT_FAILED(10003, 500, "托管凭据解密或主密钥校验失败"),
    CREDENTIAL_SCOPE_INSUFFICIENT(10004, 403, "外部凭据作用域不足"),
    PROVIDER_CAPABILITY_MISSING(10005, 409, "所绑定厂商缺少必需能力"),
    PROVIDER_RATE_LIMITED(10006, 429, "触发上游或连接限流"),
    PROVIDER_CIRCUIT_OPEN(10007, 503, "连接熔断器已开启"),
    WEBHOOK_SIGNATURE_INVALID(10008, 401, "Webhook 签名校验失败或时间戳超窗"),
    PROVIDER_UPSTREAM_ERROR(10009, 502, "外部服务调用失败"),
    INTEGRATION_CONNECTION_ACCESS_DENIED(10010, 403, "当前项目无权使用该连接"),
    PLUGIN_RELOAD_FAILED(10011, 409, "插件校验或热加载失败"),
    CICD_TRIGGER_DENIED(10012, 403, "不满足目标环境的构建触发策略"),
    INTEGRATION_BINDING_CONFLICT(10013, 409, "项目集成绑定冲突或版本冲突"),

    // ------------------------------------------------------------------
    // 11xxx 异步执行任务
    // ------------------------------------------------------------------
    EXECUTION_TASK_NOT_FOUND(11001, 404, "异步集成任务不存在"),
    EXECUTION_TASK_STATE_INVALID(11002, 409, "当前任务状态不允许该操作"),
    EXECUTION_CALLBACK_INVALID(11003, 401, "异步回调令牌无效或已过期"),
    EXECUTION_LOG_LIMIT_EXCEEDED(11004, 413, "任务日志超出单任务上限");

    private static final Map<Integer, ErrorCode> BY_CODE = Arrays.stream(values())
            .collect(Collectors.toUnmodifiableMap(ErrorCode::code, Function.identity()));

    private final int code;
    private final int httpStatus;
    private final String message;

    ErrorCode(int code, int httpStatus, String message) {
        this.code = code;
        this.httpStatus = httpStatus;
        this.message = message;
    }

    public int code() {
        return code;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String message() {
        return message;
    }

    public boolean isSuccess() {
        return code == SUCCESS.code;
    }

    /**
     * 按数字码查找错误码。
     */
    public static Optional<ErrorCode> fromCode(int code) {
        return Optional.ofNullable(BY_CODE.get(code));
    }
}