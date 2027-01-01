// SPDX-License-Identifier: MIT
package com.steadtrack.release.service;

import com.steadtrack.release.domain.ReleaseEnums.MemberStatus;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort.CompatibilityRequest;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort.CompatibilityResult;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort.CompatibilityStatus;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 基线变更时的冲突解决兼容性纯判定逻辑（规则 A）。
 *
 * <p>按 {@code merge_order} 从前到后检查每个已解决成员的 {@code effective_sha}
 * 能否干净合入新基线；仅当端口明确返回 {@link CompatibilityStatus#COMPATIBLE}
 * 时保留解决提交，其余情况（不兼容、无法判定、未配置端口、调用抛异常）
 * 全部按保守策略判定为需要重置，并记录可审计原因。</p>
 */
public final class ResolutionCompatibilityEvaluator {

    private ResolutionCompatibilityEvaluator() {
    }

    /**
     * 单个成员的兼容性判定记录。
     */
    public record Decision(
            long workItemId,
            String itemKey,
            int mergeOrder,
            boolean compatible,
            String reason) {
    }

    /**
     * 兼容性评估结果。
     */
    public record Evaluation(
            List<Decision> decisions,
            Set<Long> compatibleWorkItemIds,
            List<Decision> resetDecisions) {

        public Map<String, Object> toEventData(List<Decision> onlyReset) {
            List<Map<String, Object>> items = new ArrayList<>();
            for (Decision d : onlyReset) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("workItemId", d.workItemId());
                item.put("itemKey", d.itemKey());
                item.put("mergeOrder", d.mergeOrder());
                item.put("compatible", d.compatible());
                item.put("reason", d.reason());
                items.add(item);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("decisions", items);
            return data;
        }
    }

    /**
     * 按 merge_order 评估全部已解决成员的基线兼容性。
     *
     * @param port 兼容性探测端口（可空；为空时保守重置）
     * @param projectId 项目 ID
     * @param newBaseSha 新基线 SHA
     * @param members 候选成员列表
     * @return 评估结果
     */
    public static Evaluation evaluate(ReleaseResolutionCompatibilityPort port, long projectId,
            String newBaseSha, List<JointIterationMember> members) {
        if (members == null || members.isEmpty()) {
            return new Evaluation(List.of(), Set.of(), List.of());
        }
        List<JointIterationMember> ordered = new ArrayList<>(members);
        ordered.sort(Comparator.comparingInt(JointIterationMember::getMergeOrder));
        List<Decision> decisions = new ArrayList<>();
        Set<Long> compatibleIds = new LinkedHashSet<>();
        List<Decision> resetDecisions = new ArrayList<>();
        for (JointIterationMember m : ordered) {
            if (!hasResolution(m)) {
                continue;
            }
            Decision decision = checkOne(port, projectId, newBaseSha, m);
            decisions.add(decision);
            if (decision.compatible()) {
                compatibleIds.add(m.getWorkItemId());
            } else {
                resetDecisions.add(decision);
            }
        }
        return new Evaluation(List.copyOf(decisions),
                Collections.unmodifiableSet(compatibleIds), List.copyOf(resetDecisions));
    }

    private static boolean hasResolution(JointIterationMember m) {
        String sourceSha = ManifestRevisionRules.trimToNull(m.getSourceSha());
        String effectiveSha = ManifestRevisionRules.trimToNull(m.getEffectiveSha());
        boolean shaDiff = effectiveSha != null && sourceSha != null
                && !effectiveSha.equalsIgnoreCase(sourceSha);
        return shaDiff || m.getResolutionId() != null
                || ManifestRevisionRules.trimToNull(m.getResolvedAgainstHash()) != null
                || m.getMemberStatus() == MemberStatus.RESOLVED;
    }

    private static Decision checkOne(ReleaseResolutionCompatibilityPort port, long projectId,
            String newBaseSha, JointIterationMember m) {
        int order = m.getMergeOrder();
        String itemKey = m.getItemKey();
        if (port == null) {
            return new Decision(m.getWorkItemId(), itemKey, order, false,
                    "未配置冲突解决兼容性探测端口，保守重置到 source_sha");
        }
        List<String> sourceFiles = m.getConflictFiles() == null
                ? List.of() : List.copyOf(m.getConflictFiles());
        try {
            CompatibilityResult result = port.checkCompatibility(new CompatibilityRequest(
                    projectId, newBaseSha, m.getEffectiveSha(), sourceFiles, order));
            if (result == null || result.status() == null) {
                return new Decision(m.getWorkItemId(), itemKey, order, false,
                        "兼容性探测无有效结果，保守重置到 source_sha");
            }
            if (result.status() == CompatibilityStatus.COMPATIBLE) {
                String detail = ManifestRevisionRules.trimToNull(result.detail());
                return new Decision(m.getWorkItemId(), itemKey, order, true,
                        detail == null ? "可干净合入新基线，保留冲突解决" : detail);
            }
            String detail = ManifestRevisionRules.trimToNull(result.detail());
            String prefix = result.status() == CompatibilityStatus.INCOMPATIBLE
                    ? "无法干净合入新基线，重置到 source_sha"
                    : "兼容性无法判定，保守重置到 source_sha";
            return new Decision(m.getWorkItemId(), itemKey, order, false,
                    detail == null ? prefix : prefix + "：" + detail);
        } catch (RuntimeException ex) {
            String msg = ex.getMessage();
            if (msg == null || msg.isBlank()) {
                msg = ex.getClass().getSimpleName();
            } else if (msg.length() > 240) {
                msg = msg.substring(0, 240);
            }
            return new Decision(m.getWorkItemId(), itemKey, order, false,
                    "兼容性探测调用异常，保守重置到 source_sha：" + msg);
        }
    }
}
