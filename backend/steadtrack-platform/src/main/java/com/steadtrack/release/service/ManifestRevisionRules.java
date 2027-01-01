// SPDX-License-Identifier: MIT
package com.steadtrack.release.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.release.domain.ReleaseEnums.MemberStatus;
import com.steadtrack.release.domain.ReleaseEnums.RiskLevel;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ManifestMemberSnapshot;
import com.steadtrack.release.domain.ReleaseModels.ManifestSnapshot;
import com.steadtrack.release.dto.ReleaseExecutorDtos.MigrationCollisionDetail;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ModuleOverlapDetail;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PrecheckConflictDetail;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PrecheckResult;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 联合迭代发布核心纯函数规则引擎。
 *
 * <p>无 Spring / DB 依赖，集中实现以下核心不变量：</p>
 * <ul>
 *   <li>规范化业务键、只读实体集成分支与独立解决分支命名；</li>
 *   <li>不可变 {@code manifest_hash} 与 {@code resolved_against_hash} 的 SHA-256 指纹计算；</li>
 *   <li>规则 A（基线变更）与规则 B（前序成员变更/移除/重排）依赖失效引擎；</li>
 *   <li>L1/L2 确定性风险规则引擎（{@code final_risk_level = max(rule_risk_level, suggested_risk_level)}）；</li>
 *   <li>统一 {@link ErrorCode} 9xxx 业务异常构造。</li>
 * </ul>
 */
public final class ManifestRevisionRules {

    /** 默认目标基线引用。 */
    public static final String DEFAULT_BASE_REF = "refs/heads/main";

    /** 未解析远端基线时的 40 位零占位 SHA（保证符合 40 位十六进制契约）。 */
    public static final String ZERO_SHA = "0000000000000000000000000000000000000000";

    /** 冲突涉及任务数达到或超过该阈值时强制锁定 HIGH 风险。 */
    public static final int MULTI_TASK_HIGH_RISK_THRESHOLD = 3;

    private static final Pattern SHA_HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]{40}$");
    private static final Pattern INTEGRATION_BRANCH_PATTERN =
            Pattern.compile("^integration/ji-\\d+/r\\d+$");
    private static final Pattern RESOLUTION_BRANCH_PATTERN =
            Pattern.compile("^resolve/ji-\\d+/[^/]+/r\\d+$");

    private ManifestRevisionRules() {
    }

    // ------------------------------------------------------------------
    // 1. 标识、分支命名与路径/SHA 规范化
    // ------------------------------------------------------------------

    /**
     * 生成联合迭代集业务键（如 {@code JI-12}）。
     *
     * @param jointIterationId 联合迭代集 ID
     * @return 规范化业务键
     */
    public static String jointIterationKey(long jointIterationId) {
        return "JI-" + jointIterationId;
    }

    /**
     * 生成只读实体集成分支名称（{@code integration/ji-<id>/r<rev>}）。
     *
     * @param jointIterationId 联合迭代集 ID
     * @param revision 清单版本号
     * @return 只读集成分支名
     */
    public static String integrationBranch(long jointIterationId, int revision) {
        return "integration/ji-" + jointIterationId + "/r" + revision;
    }

    /**
     * 生成独立冲突解决分支名称（{@code resolve/ji-<id>/<itemKey>/r<rev>}）。
     *
     * @param jointIterationId 联合迭代集 ID
     * @param itemKey 工作项编号
     * @param revision 清单版本号
     * @return 独立冲突解决分支名
     */
    public static String resolutionBranch(long jointIterationId, String itemKey, int revision) {
        String safeKey = trimToNull(itemKey);
        if (safeKey == null) {
            throw badRequest("itemKey 不能为空");
        }
        return "resolve/ji-" + jointIterationId + "/" + safeKey + "/r" + revision;
    }

    /**
     * 生成冲突解决记录业务唯一键（{@code res_<ji>_<rev>_<workItemId>}）。
     *
     * @param jointIterationId 联合迭代集 ID
     * @param revision 版本号
     * @param workItemId 冲突成员工作项 ID
     * @param seqSuffix 同版本同成员重复解决序号（从 1 起）
     * @return 冲突解决业务键
     */
    public static String resolutionKey(long jointIterationId, int revision, long workItemId,
            int seqSuffix) {
        if (seqSuffix <= 1) {
            return "res_" + jointIterationId + "_" + revision + "_" + workItemId;
        }
        return "res_" + jointIterationId + "_" + revision + "_" + workItemId + "_" + seqSuffix;
    }

    /**
     * 校验是否为受保护的集成分支名格式。
     *
     * @param branchName 分支名
     * @return {@code true} 表示实体集成分支
     */
    public static boolean isIntegrationBranch(String branchName) {
        String trimmed = stripRefPrefix(branchName);
        return trimmed != null && INTEGRATION_BRANCH_PATTERN.matcher(trimmed).matches();
    }

    /**
     * 校验是否为合法的独立解决分支名格式。
     *
     * @param branchName 分支名
     * @return {@code true} 表示合规的解决分支名
     */
    public static boolean isResolutionBranch(String branchName) {
        String trimmed = stripRefPrefix(branchName);
        return trimmed != null && RESOLUTION_BRANCH_PATTERN.matcher(trimmed).matches();
    }

    /**
     * 解析目标基线引用：请求值 -> 项目发布策略默认 -> 工作区默认 -> {@link #DEFAULT_BASE_REF}。
     *
     * @param requested 请求传入值
     * @param policyDefault 项目发布策略默认值
     * @param workspaceDefault 项目工作区默认分支
     * @return 规范化后的基线引用（如 {@code refs/heads/main}）
     */
    public static String resolveBaseRef(String requested, String policyDefault,
            String workspaceDefault) {
        String candidate = firstNonBlank(requested, policyDefault, workspaceDefault,
                DEFAULT_BASE_REF);
        return normalizeBaseRef(candidate);
    }

    /**
     * 将基线分支名规范化为 {@code refs/heads/...} 形式（已含 {@code refs/} 前缀则保持）。
     *
     * @param branchOrRef 分支名或完整引用
     * @return 规范化基线引用
     */
    public static String normalizeBaseRef(String branchOrRef) {
        String s = trimToNull(branchOrRef);
        if (s == null) {
            return DEFAULT_BASE_REF;
        }
        if (s.startsWith("refs/")) {
            return s;
        }
        return "refs/heads/" + s;
    }

    /**
     * 去掉 {@code refs/heads/} 前缀得到短分支名（用于 GitLab 分支查询及分支保护比对）。
     *
     * @param branchOrRef 分支名或完整引用
     * @return 短分支名，为空时返回 {@code null}
     */
    public static String stripRefPrefix(String branchOrRef) {
        String s = trimToNull(branchOrRef);
        if (s == null) {
            return null;
        }
        if (s.startsWith("refs/heads/")) {
            return s.substring("refs/heads/".length());
        }
        return s;
    }

    /**
     * 校验提交 SHA 是否为合法的 40 位十六进制字符串。
     *
     * @param sha 提交 SHA
     * @return {@code true} 表示格式合法
     */
    public static boolean isValidSha(String sha) {
        return sha != null && SHA_HEX_PATTERN.matcher(sha.trim()).matches();
    }

    /**
     * 校验并规范化 40 位提交 SHA（转小写）。
     *
     * @param sha 原始提交 SHA
     * @param fieldName 字段提示名
     * @return 小写 40 位 SHA
     */
    public static String requireValidSha(String sha, String fieldName) {
        String trimmed = trimToNull(sha);
        if (trimmed == null || !SHA_HEX_PATTERN.matcher(trimmed).matches()) {
            throw badRequest(fieldName + " 必须为有效的 40 位十六进制提交 SHA");
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    /**
     * 截取前 8 位短 SHA 用于可读审计消息。
     *
     * @param sha 提交 SHA
     * @return 短 SHA
     */
    public static String shortSha(String sha) {
        String trimmed = trimToNull(sha);
        if (trimmed == null) {
            return "";
        }
        return trimmed.length() <= 8 ? trimmed : trimmed.substring(0, 8);
    }

    /**
     * 规范化文件路径列表（去空白、统一 {@code /}、去除前导 {@code /}、保序去重）。
     *
     * @param rawPaths 原始路径集合
     * @return 规范化后的不可变路径列表
     */
    public static List<String> normalizePaths(Collection<String> rawPaths) {
        if (rawPaths == null || rawPaths.isEmpty()) {
            return List.of();
        }
        Set<String> dedup = new LinkedHashSet<>();
        for (String raw : rawPaths) {
            String normalized = normalizePath(raw);
            if (normalized != null) {
                dedup.add(normalized);
            }
        }
        return List.copyOf(dedup);
    }

    /**
     * 规范化单个仓库相对路径。
     *
     * @param path 原始路径
     * @return 规范化路径，空白返回 {@code null}
     */
    public static String normalizePath(String path) {
        String trimmed = trimToNull(path);
        if (trimmed == null) {
            return null;
        }
        String unified = trimmed.replace('\\', '/');
        while (unified.startsWith("./")) {
            unified = unified.substring(2);
        }
        while (unified.startsWith("/")) {
            unified = unified.substring(1);
        }
        return unified.isEmpty() ? null : unified;
    }

    // ------------------------------------------------------------------
    // 2. Manifest Hash 与 resolved_against_hash 计算
    // ------------------------------------------------------------------

    /**
     * 计算不可变清单版本的 {@code manifest_hash}（SHA-256 十六进制）。
     *
     * <p>严格依据设计文档 §2.3：由 {@code (base_ref, base_sha, ordered[(work_item_id, source_sha, effective_sha)])}
     * 按确定性顺序拼接并计算 SHA-256。</p>
     *
     * @param baseRef 目标基线引用
     * @param baseSha 目标基线提交 SHA
     * @param orderedMembers 按 {@code merge_order} 升序排列的成员快照
     * @return 64 位小写 SHA-256 哈希
     */
    public static String computeManifestHash(String baseRef, String baseSha,
            List<ManifestMemberSnapshot> orderedMembers) {
        StringBuilder sb = new StringBuilder();
        sb.append("baseRef=").append(normalizeBaseRef(baseRef))
                .append("|baseSha=").append(safeLower(baseSha));
        if (orderedMembers != null) {
            for (int i = 0; i < orderedMembers.size(); i++) {
                ManifestMemberSnapshot m = orderedMembers.get(i);
                sb.append("|#").append(i + 1)
                        .append(":item=").append(m.workItemId())
                        .append(":order=").append(m.mergeOrder())
                        .append(":src=").append(safeLower(m.sourceSha()))
                        .append(":eff=").append(safeLower(m.effectiveSha()));
            }
        }
        return sha256Hex(sb.toString());
    }

    /**
     * 计算第 {@code k} 位成员冲突解决的依赖基线指纹（兼容无显式 {@code sourceSha} 的调用）。
     *
     * @param baseSha 基线提交 SHA
     * @param precedingMembers 前序成员列表（按 {@code merge_order} 严格升序）
     * @return 64 位小写 SHA-256 依赖指纹
     */
    public static String computeResolvedAgainstHash(String baseSha,
            List<ManifestMemberSnapshot> precedingMembers) {
        return computeResolvedAgainstHash(baseSha, "", precedingMembers);
    }

    /**
     * 计算第 {@code k} 位成员冲突解决的依赖基线指纹：
     * {@code resolved_against_hash = SHA256(base_sha || member_source_sha || [(m_1, e_1)...(m_{k-1}, e_{k-1})])}。
     *
     * <p>将成员自身的 {@code sourceSha} 一并纳入指纹计算，确保成员执行 {@code SYNC_SOURCE} 同步新提交、
     * 基线变更或任何前序成员被移除/重排/更新 {@code effectiveSha} 时，该指纹立即失效。</p>
     *
     * @param baseSha 基线提交 SHA
     * @param memberSourceSha 当前冲突成员自身的源提交 SHA
     * @param precedingMembers 前序成员列表（按 {@code merge_order} 严格升序）
     * @return 64 位小写 SHA-256 依赖指纹
     */
    public static String computeResolvedAgainstHash(String baseSha, String memberSourceSha,
            List<ManifestMemberSnapshot> precedingMembers) {
        StringBuilder sb = new StringBuilder();
        sb.append("base=").append(safeLower(baseSha))
                .append("|src=").append(safeLower(memberSourceSha));
        if (precedingMembers != null) {
            for (int i = 0; i < precedingMembers.size(); i++) {
                ManifestMemberSnapshot p = precedingMembers.get(i);
                sb.append("|p").append(i + 1)
                        .append(":").append(p.workItemId())
                        .append("@").append(safeLower(p.effectiveSha()));
            }
        }
        return sha256Hex(sb.toString());
    }

    /**
     * 从领域成员列表构造按 {@code merge_order} 排序的不可变 {@link ManifestSnapshot}。
     *
     * @param jointIterationId 联合迭代集 ID
     * @param revision 版本号
     * @param baseRef 目标基线引用
     * @param baseSha 目标基线提交 SHA
     * @param members 成员列表
     * @return 不可变清单快照
     */
    public static ManifestSnapshot buildManifestSnapshot(long jointIterationId, int revision,
            String baseRef, String baseSha, List<JointIterationMember> members) {
        List<ManifestMemberSnapshot> snapshots = toMemberSnapshots(members);
        return new ManifestSnapshot(jointIterationId, revision, normalizeBaseRef(baseRef),
                safeLower(baseSha), snapshots);
    }

    /**
     * 将 {@link ManifestSnapshot} 转为持久化 JSON Map 结构。
     *
     * @param snapshot 不可变清单快照
     * @param manifestHash 清单 SHA-256 哈希
     * @return 适合存入 {@code manifest_json} 的有序 Map
     */
    public static Map<String, Object> toManifestJsonMap(ManifestSnapshot snapshot,
            String manifestHash) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("jointIterationId", snapshot.jointIterationId());
        root.put("jointIterationKey", jointIterationKey(snapshot.jointIterationId()));
        root.put("revision", snapshot.revision());
        root.put("baseRef", snapshot.baseRef());
        root.put("baseSha", snapshot.baseSha());
        root.put("manifestHash", manifestHash);
        List<Map<String, Object>> memberList = new ArrayList<>();
        for (ManifestMemberSnapshot m : snapshot.members()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("workItemId", m.workItemId());
            item.put("itemKey", m.itemKey());
            item.put("producerType", m.producerType() == null ? null : m.producerType().name());
            item.put("producerRef", m.producerRef());
            item.put("mergeOrder", m.mergeOrder());
            item.put("sourceBranch", m.sourceBranch());
            item.put("sourceSha", m.sourceSha());
            item.put("effectiveSha", m.effectiveSha());
            item.put("resolutionKey", m.resolutionKey());
            item.put("resolutionBranch", m.resolutionBranch());
            item.put("resolvedAgainstHash", m.resolvedAgainstHash());
            memberList.add(item);
        }
        root.put("members", memberList);
        return root;
    }

    /**
     * 将成员实体列表转换为按顺序排列的不可变快照列表。
     *
     * @param members 成员列表
     * @return 快照列表
     */
    public static List<ManifestMemberSnapshot> toMemberSnapshots(
            List<JointIterationMember> members) {
        if (members == null || members.isEmpty()) {
            return List.of();
        }
        List<ManifestMemberSnapshot> snapshots = new ArrayList<>(members.size());
        for (JointIterationMember m : members) {
            snapshots.add(toMemberSnapshot(m));
        }
        return List.copyOf(snapshots);
    }

    /**
     * 单个成员转换为快照记录。
     *
     * @param m 成员实体
     * @return 不可变快照记录
     */
    public static ManifestMemberSnapshot toMemberSnapshot(JointIterationMember m) {
        String effective = trimToNull(m.getEffectiveSha());
        if (effective == null) {
            effective = m.getSourceSha();
        }
        return new ManifestMemberSnapshot(
                m.getWorkItemId(),
                m.getItemKey(),
                m.getProducerType(),
                m.getProducerRef(),
                m.getMergeOrder(),
                m.getSourceBranch(),
                safeLower(m.getSourceSha()),
                safeLower(effective),
                m.getResolutionKey(),
                m.getResolutionBranch(),
                m.getResolvedAgainstHash());
    }

    // ------------------------------------------------------------------
    // 3. resolved_against_hash 依赖失效引擎（规则 A & 规则 B）
    // ------------------------------------------------------------------

    /**
     * 依赖失效评估结果。
     *
     * @param evaluatedMembers 重整并完成失效处理后的成员列表
     * @param invalidatedWorkItemIds 本次触发失效回退的工作项 ID 列表
     * @param invalidatedResolutionIds 本次被作废的冲突解决记录 ID 列表
     */
    public record InvalidationOutcome(
            List<JointIterationMember> evaluatedMembers,
            List<Long> invalidatedWorkItemIds,
            List<Long> invalidatedResolutionIds) {
    }

    /**
     * 执行 {@code resolved_against_hash} 依赖失效引擎（设计文档 §4.2）：
     * <ul>
     *   <li><strong>规则 A（基线变更）</strong>：当 {@code baseShaChanged} 为 {@code true} 时，
     *       若不允许暂存保持（默认强制重验），或成员与新 {@code baseSha} 指纹不匹配，
     *       重置回 {@code source_sha} 并标记 {@code INVALIDATED}；</li>
     *   <li><strong>规则 B（前序成员变更/移除/重排）</strong>：按 {@code merge_order} 从前向后扫描，
     *       维护实时前序集合 {@code P_k}，若成员曾做过冲突解决（{@code effective_sha != source_sha}
     *       或存在 {@code resolutionId}/{@code resolvedAgainstHash}）且依赖指纹与
     *       {@code SHA256(newBaseSha || P_k)} 不匹配，则强制重置 {@code effective_sha = source_sha}、
     *       清空 {@code resolution_id}/{@code resolution_branch}/{@code resolved_against_hash}、
     *       标记 {@code INVALIDATED}，并级联引起后续成员 {@code P_{k+1}} 指纹变更。</li>
     * </ul>
     *
     * @param newBaseSha 目标清单版本的基线提交 SHA
     * @param baseShaChanged 相比上一版本基线 SHA 是否变化
     * @param keepResolutionsOnBaseChange 若为 {@code false}，基线变化时直接令所有已解决提交失效；
     *                                    若为 {@code true}，仍按 {@code resolvedAgainstHash} 校验
     *                                    （因 {@code newBaseSha} 已包含在哈希内，仅当新基线一致时才命中）
     * @param orderedMembers 待评估成员列表（方法内部会按 {@code mergeOrder} 重排为 1..N）
     * @return 依赖失效处理结果
     */
    public static InvalidationOutcome evaluateDependencyInvalidation(
            String newBaseSha,
            boolean baseShaChanged,
            boolean keepResolutionsOnBaseChange,
            List<JointIterationMember> orderedMembers) {
        return evaluateDependencyInvalidation(null, newBaseSha, baseShaChanged,
                keepResolutionsOnBaseChange, Set.of(), orderedMembers);
    }

    /**
     * 基线兼容性感知的依赖失效判定。
     *
     * <p>规则 A：当基线变更且 {@code compatibleWorkItemIds} 明确包含某已解决成员时，
     * 保留其 {@code effective_sha} 与解决引用；哈希校验基于旧基线计算，
     * 以检测前序成员被重置/变更引起的规则 B 级联失效。未包含在兼容集合中的成员
     * 在基线变更时一律重置回 {@code source_sha}。</p>
     *
     * @param previousBaseSha 上一版本基线 SHA（用于兼容保留成员的规则 B 级联校验）
     * @param newBaseSha 新版本基线 SHA
     * @param baseShaChanged 基线是否变化
     * @param keepResolutionsOnBaseChange 是否无条件保留（历史兼容语义）
     * @param compatibleWorkItemIds 经兼容性探测明确可保留的成员工作项 ID 集合
     * @param orderedMembers 待评估成员列表
     * @return 依赖失效处理结果
     */
    public static InvalidationOutcome evaluateDependencyInvalidation(
            String previousBaseSha,
            String newBaseSha,
            boolean baseShaChanged,
            boolean keepResolutionsOnBaseChange,
            Set<Long> compatibleWorkItemIds,
            List<JointIterationMember> orderedMembers) {
        if (orderedMembers == null || orderedMembers.isEmpty()) {
            return new InvalidationOutcome(List.of(), List.of(), List.of());
        }
        String normalizedBaseSha = safeLower(newBaseSha);
        String normalizedPreviousBaseSha = safeLower(previousBaseSha);
        Set<Long> compatibleIds = compatibleWorkItemIds == null
                ? Set.of() : compatibleWorkItemIds;
        List<JointIterationMember> result = new ArrayList<>(orderedMembers.size());
        List<ManifestMemberSnapshot> precedingSnapshots = new ArrayList<>(orderedMembers.size());
        List<Long> invalidatedItemIds = new ArrayList<>();
        List<Long> invalidatedResolutionIds = new ArrayList<>();

        for (int i = 0; i < orderedMembers.size(); i++) {
            JointIterationMember sourceMember = orderedMembers.get(i);
            JointIterationMember m = copyMemberForNewRevision(sourceMember, i + 1);
            String sourceSha = safeLower(m.getSourceSha());
            String effectiveSha = trimToNull(m.getEffectiveSha()) == null
                    ? sourceSha : safeLower(m.getEffectiveSha());
            m.setSourceSha(sourceSha);
            m.setEffectiveSha(effectiveSha);

            boolean hasResolution = !effectiveSha.equals(sourceSha)
                    || m.getResolutionId() != null
                    || trimToNull(m.getResolvedAgainstHash()) != null;

            if (hasResolution) {
                boolean compatKept = baseShaChanged && !keepResolutionsOnBaseChange
                        && compatibleIds.contains(m.getWorkItemId());
                boolean baseInvalidated = baseShaChanged && !keepResolutionsOnBaseChange
                        && !compatKept;
                String hashBase = compatKept && normalizedPreviousBaseSha != null
                        ? normalizedPreviousBaseSha : normalizedBaseSha;
                String expectedHash = computeResolvedAgainstHash(hashBase, sourceSha,
                        precedingSnapshots);
                String actualHash = trimToNull(m.getResolvedAgainstHash());
                boolean hashMismatch = actualHash == null || !expectedHash.equals(actualHash);
                if (baseInvalidated || hashMismatch) {
                    if (m.getResolutionId() != null) {
                        invalidatedResolutionIds.add(m.getResolutionId());
                    }
                    m.setEffectiveSha(sourceSha);
                    m.setResolutionId(null);
                    m.setResolutionKey(null);
                    m.setResolutionBranch(null);
                    m.setResolvedAgainstHash(null);
                    m.setMemberStatus(MemberStatus.INVALIDATED);
                    m.setConflictFiles(List.of());
                    invalidatedItemIds.add(m.getWorkItemId());
                } else {
                    m.setMemberStatus(MemberStatus.RESOLVED);
                }
            } else {
                // 未解决冲突的普通成员在新版本进入待预检态
                if (m.getMemberStatus() != MemberStatus.SOURCE_UPDATED) {
                    m.setMemberStatus(MemberStatus.PENDING);
                }
                m.setConflictFiles(List.of());
            }

            result.add(m);
            precedingSnapshots.add(toMemberSnapshot(m));
        }

        return new InvalidationOutcome(
                List.copyOf(result),
                List.copyOf(invalidatedItemIds),
                List.copyOf(invalidatedResolutionIds));
    }

    private static JointIterationMember copyMemberForNewRevision(JointIterationMember src,
            int newMergeOrder) {
        JointIterationMember copy = new JointIterationMember();
        copy.setJointIterationId(src.getJointIterationId());
        copy.setWorkItemId(src.getWorkItemId());
        copy.setItemKey(src.getItemKey());
        copy.setItemTitle(src.getItemTitle());
        copy.setItemType(src.getItemType());
        copy.setProducerType(src.getProducerType());
        copy.setProducerRef(src.getProducerRef());
        copy.setMergeOrder(newMergeOrder);
        copy.setSourceBranch(src.getSourceBranch());
        copy.setSourceSha(src.getSourceSha());
        copy.setEffectiveSha(src.getEffectiveSha());
        copy.setLatestSourceSha(src.getLatestSourceSha());
        copy.setSourceUpdated(src.isSourceUpdated());
        copy.setResolutionId(src.getResolutionId());
        copy.setResolutionKey(src.getResolutionKey());
        copy.setResolutionBranch(src.getResolutionBranch());
        copy.setResolvedAgainstHash(src.getResolvedAgainstHash());
        copy.setMemberStatus(src.getMemberStatus());
        copy.setConflictFiles(src.getConflictFiles() == null
                ? List.of() : new ArrayList<>(src.getConflictFiles()));
        copy.setChangedFiles(src.getChangedFiles() == null
                ? List.of() : new ArrayList<>(src.getChangedFiles()));
        copy.setAcceptanceTestCommands(src.getAcceptanceTestCommands() == null
                ? List.of() : new ArrayList<>(src.getAcceptanceTestCommands()));
        copy.setActive(true);
        return copy;
    }

    // ------------------------------------------------------------------
    // 4. L1/L2 确定性风险规则引擎（禁止 AI 降级）
    // ------------------------------------------------------------------

    /**
     * 基于预检结果与项目路径通配规则，确定性判定编排器风险下界 {@code rule_risk_level}。
     *
     * <p>判定铁律（满足任一即命中对应最高等级）：</p>
     * <ul>
     *   <li><strong>HIGH</strong>：命中 {@code highRiskPathPatterns}（如 DB 迁移/权限/安全/支付/CI 配置）、
     *       存在数据库迁移版本号碰撞、或单一/关联冲突涉及任务数 {@code >= 3}；</li>
     *   <li><strong>MEDIUM</strong>：发生过冲突并已解决、存在尚未解决的普通 L1 冲突、
     *       存在 L2 模块重叠改动、或命中 {@code mediumRiskPathPatterns}；</li>
     *   <li><strong>LOW</strong>：其余情况。</li>
     * </ul>
     *
     * @param members 当前版本成员列表
     * @param precheckResult 执行器 L1/L2 预检结果（可空）
     * @param highRiskPathPatterns 高风险路径通配规则列表
     * @param mediumRiskPathPatterns 中风险路径通配规则列表
     * @param hasResolvedConflicts 本版本成员是否携带已解决的历史冲突记录
     * @param maxHistoricalConflictTasks 历史或当前冲突记录涉及的最大任务数
     * @return 不可降级的确定性规则风险下界
     */
    public static RiskLevel evaluateRuleRiskLevel(
            List<JointIterationMember> members,
            PrecheckResult precheckResult,
            List<String> highRiskPathPatterns,
            List<String> mediumRiskPathPatterns,
            boolean hasResolvedConflicts,
            int maxHistoricalConflictTasks) {

        Set<String> allCandidatePaths = new LinkedHashSet<>();
        if (members != null) {
            for (JointIterationMember m : members) {
                if (m.getChangedFiles() != null) {
                    allCandidatePaths.addAll(normalizePaths(m.getChangedFiles()));
                }
                if (m.getConflictFiles() != null) {
                    allCandidatePaths.addAll(normalizePaths(m.getConflictFiles()));
                }
            }
        }
        if (precheckResult != null) {
            if (precheckResult.hitHighRiskPaths() != null
                    && !precheckResult.hitHighRiskPaths().isEmpty()) {
                return RiskLevel.HIGH;
            }
            if (precheckResult.migrationCollisions() != null
                    && !precheckResult.migrationCollisions().isEmpty()) {
                return RiskLevel.HIGH;
            }
            if (precheckResult.l1Conflicts() != null) {
                for (PrecheckConflictDetail conflict : precheckResult.l1Conflicts()) {
                    if (conflict.conflictFiles() != null) {
                        allCandidatePaths.addAll(normalizePaths(conflict.conflictFiles()));
                    }
                    int involvedCount = 1 + (conflict.conflictWithWorkItemIds() == null
                            ? 0 : conflict.conflictWithWorkItemIds().size());
                    if (involvedCount >= MULTI_TASK_HIGH_RISK_THRESHOLD) {
                        return RiskLevel.HIGH;
                    }
                }
            }
            if (precheckResult.unmergeableBinaryOrLockFiles() != null) {
                allCandidatePaths.addAll(
                        normalizePaths(precheckResult.unmergeableBinaryOrLockFiles()));
            }
        }

        if (maxHistoricalConflictTasks >= MULTI_TASK_HIGH_RISK_THRESHOLD) {
            return RiskLevel.HIGH;
        }
        if (anyPathMatches(allCandidatePaths, highRiskPathPatterns)) {
            return RiskLevel.HIGH;
        }

        if (hasResolvedConflicts) {
            return RiskLevel.MEDIUM;
        }
        if (precheckResult != null) {
            if (precheckResult.hitMediumRiskPaths() != null
                    && !precheckResult.hitMediumRiskPaths().isEmpty()) {
                return RiskLevel.MEDIUM;
            }
            if (precheckResult.l2Overlaps() != null && !precheckResult.l2Overlaps().isEmpty()) {
                return RiskLevel.MEDIUM;
            }
            if (precheckResult.l1Conflicts() != null && !precheckResult.l1Conflicts().isEmpty()) {
                return RiskLevel.MEDIUM;
            }
            if (precheckResult.unmergeableBinaryOrLockFiles() != null
                    && !precheckResult.unmergeableBinaryOrLockFiles().isEmpty()) {
                return RiskLevel.MEDIUM;
            }
        }
        if (anyPathMatches(allCandidatePaths, mediumRiskPathPatterns)) {
            return RiskLevel.MEDIUM;
        }
        return RiskLevel.LOW;
    }

    /**
     * 针对单次冲突解决记录计算确定性规则风险下界。
     *
     * @param conflictFiles 冲突文件列表
     * @param modifiedFiles 解决过程中修改的文件列表
     * @param conflictWithItemIds 冲突涉及的前序工作项 ID 列表
     * @param highRiskPathPatterns 高风险路径规则
     * @param mediumRiskPathPatterns 中风险路径规则
     * @return 冲突解决规则风险下界（至少为 {@link RiskLevel#MEDIUM}）
     */
    public static RiskLevel evaluateConflictResolutionRuleRisk(
            List<String> conflictFiles,
            List<String> modifiedFiles,
            List<Long> conflictWithItemIds,
            List<String> highRiskPathPatterns,
            List<String> mediumRiskPathPatterns) {
        int involvedTaskCount = 1 + (conflictWithItemIds == null ? 0 : conflictWithItemIds.size());
        if (involvedTaskCount >= MULTI_TASK_HIGH_RISK_THRESHOLD) {
            return RiskLevel.HIGH;
        }
        Set<String> paths = new LinkedHashSet<>();
        paths.addAll(normalizePaths(conflictFiles));
        paths.addAll(normalizePaths(modifiedFiles));
        if (anyPathMatches(paths, highRiskPathPatterns)) {
            return RiskLevel.HIGH;
        }
        // 发生过冲突并解决至少为 MEDIUM
        if (anyPathMatches(paths, mediumRiskPathPatterns)) {
            return RiskLevel.MEDIUM;
        }
        return RiskLevel.MEDIUM;
    }

    /**
     * 严格计算最终风险等级：{@code final_risk_level = max(rule_risk_level, suggested_risk_level)}，
     * 禁止任何降级。
     *
     * @param ruleRiskLevel 规则引擎判定的确定性下界
     * @param suggestedRiskLevel 执行器或解决者建议等级（可空）
     * @return 不可降级的最终风险等级
     */
    public static RiskLevel computeFinalRiskLevel(RiskLevel ruleRiskLevel,
            RiskLevel suggestedRiskLevel) {
        return RiskLevel.max(ruleRiskLevel, suggestedRiskLevel);
    }

    /**
     * 显式校验不允许外部将风险等级降低至规则下界以下。
     *
     * @param ruleRiskLevel 规则下界
     * @param requestedRiskLevel 外部尝试设定的等级
     */
    public static void enforceNoRiskDowngrade(RiskLevel ruleRiskLevel,
            RiskLevel requestedRiskLevel) {
        RiskLevel baseline = ruleRiskLevel == null ? RiskLevel.LOW : ruleRiskLevel;
        if (requestedRiskLevel != null && requestedRiskLevel.severity() < baseline.severity()) {
            throw riskDowngradeForbidden(
                    "确定性规则风险下界为 " + baseline + "，禁止降级为 " + requestedRiskLevel);
        }
    }

    /**
     * 判断当前版本是否需要人工冻结审批。
     *
     * @param finalRiskLevel 最终风险等级
     * @param requireApprovalForLowRisk 项目策略是否要求 LOW 风险也需审批
     * @return {@code true} 表示必须人工审批冻结
     */
    public static boolean requiresHumanApproval(RiskLevel finalRiskLevel,
            boolean requireApprovalForLowRisk) {
        if (finalRiskLevel == RiskLevel.HIGH || finalRiskLevel == RiskLevel.MEDIUM) {
            return true;
        }
        return requireApprovalForLowRisk;
    }

    /**
     * 判断预检结果是否命中 L1 强阻断条件。
     *
     * @param result 预检输出
     * @return {@code true} 表示存在 L1 阻断（不可派生集成分支）
     */
    public static boolean hasL1BlockingFailure(PrecheckResult result) {
        if (result == null) {
            return true;
        }
        if (!result.passed()) {
            return true;
        }
        if (result.l1Conflicts() != null && !result.l1Conflicts().isEmpty()) {
            return true;
        }
        if (result.migrationCollisions() != null && !result.migrationCollisions().isEmpty()) {
            return true;
        }
        return result.unmergeableBinaryOrLockFiles() != null
                && !result.unmergeableBinaryOrLockFiles().isEmpty();
    }

    /**
     * 从文件集合中筛选出命中指定通配规则列表的文件。
     *
     * @param paths 文件路径集合
     * @param patterns Ant 风格通配模式列表
     * @return 命中的规范化文件列表
     */
    public static List<String> findMatchingPaths(Collection<String> paths,
            Collection<String> patterns) {
        if (paths == null || paths.isEmpty() || patterns == null || patterns.isEmpty()) {
            return List.of();
        }
        List<String> matched = new ArrayList<>();
        for (String path : normalizePaths(paths)) {
            if (matchesAnyPattern(path, patterns)) {
                matched.add(path);
            }
        }
        return List.copyOf(matched);
    }

    /**
     * 检查集合中是否存在任意路径命中通配模式。
     *
     * @param paths 文件路径集合
     * @param patterns 通配模式列表
     * @return {@code true} 表示命中
     */
    public static boolean anyPathMatches(Collection<String> paths, Collection<String> patterns) {
        if (paths == null || paths.isEmpty() || patterns == null || patterns.isEmpty()) {
            return false;
        }
        for (String path : paths) {
            String normalized = normalizePath(path);
            if (normalized != null && matchesAnyPattern(normalized, patterns)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断单个文件路径是否匹配任意 Ant 风格通配规则（支持 {@code **}、{@code *}、{@code ?}）。
     *
     * @param path 仓库相对路径
     * @param patterns 通配模式列表
     * @return {@code true} 表示匹配
     */
    public static boolean matchesAnyPattern(String path, Collection<String> patterns) {
        String normalizedPath = normalizePath(path);
        if (normalizedPath == null || patterns == null || patterns.isEmpty()) {
            return false;
        }
        for (String pattern : patterns) {
            String normalizedPattern = normalizePath(pattern);
            if (normalizedPattern != null && matchGlob(normalizedPattern, normalizedPath)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchGlob(String pattern, String path) {
        String regex = globToRegex(pattern);
        return Pattern.compile(regex).matcher(path).matches();
    }

    private static String globToRegex(String glob) {
        StringBuilder regex = new StringBuilder("^");
        int i = 0;
        while (i < glob.length()) {
            char c = glob.charAt(i);
            if (c == '*') {
                if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                    // 处理 **/ （零个或多个目录段）与 **（跨目录任意字符）
                    if (i + 2 < glob.length() && glob.charAt(i + 2) == '/') {
                        regex.append("(?:.*/)?");
                        i += 3;
                    } else {
                        regex.append(".*");
                        i += 2;
                    }
                } else {
                    regex.append("[^/]*");
                    i++;
                }
            } else if (c == '?') {
                regex.append("[^/]");
                i++;
            } else {
                if ("\\.[]{}()+-^$|".indexOf(c) >= 0) {
                    regex.append('\\');
                }
                regex.append(c);
                i++;
            }
        }
        regex.append('$');
        return regex.toString();
    }

    // ------------------------------------------------------------------
    // 5. 字符串与哈希工具
    // ------------------------------------------------------------------

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    public static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String v : values) {
            String trimmed = trimToNull(v);
            if (trimmed != null) {
                return trimmed;
            }
        }
        return null;
    }

    private static String safeLower(String value) {
        String trimmed = trimToNull(value);
        return trimmed == null ? "" : trimmed.toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------
    // 6. 统一业务异常工厂（映射 ErrorCode 9xxx）
    // ------------------------------------------------------------------

    public static BusinessException notFound(long jointIterationId) {
        return new BusinessException(ErrorCode.RELEASE_NOT_FOUND,
                "联合迭代集 " + jointIterationKey(jointIterationId) + " 不存在");
    }

    public static BusinessException revisionNotFound(long jointIterationId, int revision) {
        return new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND,
                "联合迭代集 " + jointIterationKey(jointIterationId) + " 的版本 r" + revision + " 不存在");
    }

    public static BusinessException ownershipConflict(String detail, Object payload) {
        return new BusinessException(ErrorCode.RELEASE_MEMBER_OWNERSHIP_CONFLICT, detail, payload);
    }

    public static BusinessException memberNotFound(String detail) {
        return new BusinessException(ErrorCode.RELEASE_MEMBER_NOT_FOUND, detail);
    }

    public static BusinessException candidateNotFound(String detail) {
        return new BusinessException(ErrorCode.RELEASE_CANDIDATE_NOT_FOUND, detail);
    }

    public static BusinessException invalidState(String detail) {
        return new BusinessException(ErrorCode.RELEASE_INVALID_STATE, detail);
    }

    public static BusinessException baseShaDrift(String detail, Object payload) {
        return new BusinessException(ErrorCode.RELEASE_BASE_SHA_DRIFT, detail, payload);
    }

    public static BusinessException conflictUnresolved(String detail, Object payload) {
        return new BusinessException(ErrorCode.RELEASE_CONFLICT_UNRESOLVED, detail, payload);
    }

    public static BusinessException highRiskApprovalRequired(String detail, Object payload) {
        return new BusinessException(ErrorCode.RELEASE_HIGH_RISK_APPROVAL_REQUIRED, detail, payload);
    }

    public static BusinessException riskDowngradeForbidden(String detail) {
        return new BusinessException(ErrorCode.RELEASE_RISK_DOWNGRADE_FORBIDDEN, detail);
    }

    public static BusinessException policyVersionConflict(String detail) {
        return new BusinessException(ErrorCode.RELEASE_POLICY_VERSION_CONFLICT, detail);
    }

    public static BusinessException forbidden(String detail) {
        return new BusinessException(ErrorCode.RELEASE_FORBIDDEN, detail);
    }

    public static BusinessException branchProtected(String detail) {
        return new BusinessException(ErrorCode.RELEASE_BRANCH_PROTECTED, detail);
    }

    public static BusinessException badRequest(String detail) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, detail);
    }

    /**
     * 回滚后二次重发防丢代码阻断异常（错误码 9015，HTTP 409）。
     *
     * @param detail 阻断原因与安全重放提示
     * @param payload 结构化上下文（含回滚快照及旧提交信息）
     * @return 业务异常
     */
    public static BusinessException rollbackReapplyUnsafe(String detail, Object payload) {
        return new BusinessException(ErrorCode.RELEASE_SNAPSHOT_NOT_FOUND, detail, payload, 409);
    }
}
