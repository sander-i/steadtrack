// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.repository.AiRepository;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * AI 任务提交 SHA 与代码元信息解析工具（STEADTRACK-115）。
 *
 * <p>统一封装当前任务提取、上游链回溯（{@code retryOfJobId} / {@code previousJobId} /
 * {@code transferredFromJobId} / {@code assignedFromJobId}）、同工作项历史任务兜底及
 * 远端分支 head 查询逻辑，供阶段推进、人工重试与阶段结果解析复用。</p>
 */
public final class AiJobCommitResolver {

    private static final Logger log = LoggerFactory.getLogger(AiJobCommitResolver.class);

    /** 上游任务链最大回溯节点数，防止异常循环引用导致死循环或过度查询。 */
    private static final int MAX_UPSTREAM_HOPS = 20;

    /** 同工作项历史任务最大扫描条数。 */
    private static final int MAX_ITEM_HISTORY_SCAN = 50;

    private static final String[] COMMIT_SHA_KEYS = {
        "commitSha", "headSha", "commit", "sourceSha", "sourceHeadSha"
    };

    private static final String[] BRANCH_KEYS = {
        "branch", "sourceBranch"
    };

    private static final String[] BASE_SHA_KEYS = {
        "baseSha", "startSha"
    };

    private static final String[] UPSTREAM_JOB_ID_KEYS = {
        "retryOfJobId", "previousJobId", "transferredFromJobId", "assignedFromJobId"
    };

    /** 解析来源：当前任务结果。 */
    public static final String SOURCE_JOB_RESULT = "JOB_RESULT";
    /** 解析来源：当前任务载荷。 */
    public static final String SOURCE_JOB_PAYLOAD = "JOB_PAYLOAD";
    /** 解析来源：当前任务进度快照。 */
    public static final String SOURCE_JOB_SNAPSHOT = "JOB_SNAPSHOT";
    /** 解析来源：上游任务链（previousJobId / retryOfJobId 等）。 */
    public static final String SOURCE_UPSTREAM_JOB = "UPSTREAM_JOB";
    /** 解析来源：同工作项历史任务。 */
    public static final String SOURCE_ITEM_HISTORY = "ITEM_HISTORY";
    /** 解析来源：远端 GitLab 分支最新提交。 */
    public static final String SOURCE_REMOTE_BRANCH = "REMOTE_BRANCH";

    private AiJobCommitResolver() {
    }

    /**
     * 提交 SHA 解析结果。
     *
     * @param commitSha 解析到的提交 SHA（已 trim 且非空）
     * @param source 解析来源常量
     * @param sourceJobId 命中的来源任务 ID（来自远端分支或仅查到 SHA 时可为 null）
     */
    public record CommitResolution(String commitSha, String source, Long sourceJobId) {
    }

    /**
     * 从当前任务及上游任务链继承的代码元信息。
     *
     * @param commitSha 提交 SHA（可为 null）
     * @param branch 分支名（可为 null）
     * @param baseSha 基线提交 SHA（可为 null）
     */
    public record InheritedMetadata(String commitSha, String branch, String baseSha) {
    }

    /**
     * 从单个 Map 中按优先级提取提交 SHA。
     *
     * @param map 载荷、结果或快照 Map
     * @return 非空提交 SHA，缺失返回 null
     */
    public static String extractCommitShaFromMap(Map<String, Object> map) {
        return firstTrimmed(map, COMMIT_SHA_KEYS);
    }

    /**
     * 从单个 Map 中按优先级提取分支名。
     *
     * @param map 载荷、结果或快照 Map
     * @return 非空分支名，缺失返回 null
     */
    public static String extractBranchFromMap(Map<String, Object> map) {
        return firstTrimmed(map, BRANCH_KEYS);
    }

    /**
     * 从单个 Map 中按优先级提取基线提交 SHA。
     *
     * @param map 载荷、结果或快照 Map
     * @return 非空基线提交 SHA，缺失返回 null
     */
    public static String extractBaseShaFromMap(Map<String, Object> map) {
        return firstTrimmed(map, BASE_SHA_KEYS);
    }

    /**
     * 仅从单个任务自身（result -> payload -> progressSnapshot）提取提交 SHA。
     *
     * @param job 任务实体
     * @return 命中结果，缺失返回 empty
     */
    public static Optional<CommitResolution> extractDirectCommit(Job job) {
        if (job == null) {
            return Optional.empty();
        }
        String fromResult = extractCommitShaFromMap(job.result());
        if (fromResult != null) {
            return Optional.of(new CommitResolution(fromResult, SOURCE_JOB_RESULT, job.id()));
        }
        String fromPayload = extractCommitShaFromMap(job.payload());
        if (fromPayload != null) {
            return Optional.of(new CommitResolution(fromPayload, SOURCE_JOB_PAYLOAD, job.id()));
        }
        String fromSnapshot = extractCommitShaFromMap(jobSnapshot(job));
        if (fromSnapshot != null) {
            return Optional.of(new CommitResolution(fromSnapshot, SOURCE_JOB_SNAPSHOT, job.id()));
        }
        return Optional.empty();
    }

    /**
     * 仅从单个任务自身提取提交 SHA 字符串。
     *
     * @param job 任务实体
     * @return 非空提交 SHA，缺失返回 null
     */
    public static String extractDirectCommitSha(Job job) {
        return extractDirectCommit(job).map(CommitResolution::commitSha).orElse(null);
    }

    /**
     * 仅从单个任务自身（result -> payload -> progressSnapshot）提取分支名。
     *
     * @param job 任务实体
     * @return 非空分支名，缺失返回 null
     */
    public static String extractDirectBranch(Job job) {
        if (job == null) {
            return null;
        }
        for (Map<String, Object> map : List.of(
                nonNullMap(job.result()),
                nonNullMap(job.payload()),
                jobSnapshot(job))) {
            String branch = extractBranchFromMap(map);
            if (branch != null) {
                return branch;
            }
        }
        return null;
    }

    /**
     * 仅从单个任务自身（payload -> progressSnapshot -> result）提取基线提交 SHA。
     *
     * @param job 任务实体
     * @return 非空基线提交 SHA，缺失返回 null
     */
    public static String extractDirectBaseSha(Job job) {
        if (job == null) {
            return null;
        }
        for (Map<String, Object> map : List.of(
                nonNullMap(job.payload()),
                jobSnapshot(job),
                nonNullMap(job.result()))) {
            String sha = extractBaseShaFromMap(map);
            if (sha != null) {
                return sha;
            }
        }
        return null;
    }

    /**
     * 多级兜底解析任务提交 SHA：
     * <ol>
     *   <li>当前任务自身（result -> payload -> progressSnapshot）</li>
     *   <li>上游任务链回溯（retryOfJobId / previousJobId / transferredFromJobId / assignedFromJobId）</li>
     *   <li>同工作项最近带有效提交 SHA 的任务（优先同分支成功/待审批任务，并兼容 latestSucceededCodingSha）</li>
     *   <li>远端分支最新提交 SHA（由调用方按需提供查询器）</li>
     * </ol>
     *
     * @param job 目标任务
     * @param repository 任务仓储（可为 null，为 null 时跳过库表回溯）
     * @param preferredBranch 期望匹配的分支名（可为 null）
     * @param remoteBranchHeadSupplier 远端分支 head 查询器（可为 null）
     * @return 解析结果，全部失败返回 empty
     */
    public static Optional<CommitResolution> resolveCommitSha(
            Job job,
            AiRepository repository,
            String preferredBranch,
            Supplier<String> remoteBranchHeadSupplier) {
        if (job == null) {
            return Optional.empty();
        }
        Optional<CommitResolution> direct = extractDirectCommit(job);
        if (direct.isPresent()) {
            return direct;
        }

        String targetBranch = trimToNull(preferredBranch);
        if (targetBranch == null) {
            targetBranch = extractDirectBranch(job);
        }

        if (repository != null) {
            Optional<CommitResolution> upstream =
                    findCommitInUpstreamChain(job, repository, targetBranch);
            if (upstream.isPresent()) {
                return upstream;
            }
            Optional<CommitResolution> itemHistory = findCommitInItemHistory(
                    job, repository, targetBranch);
            if (itemHistory.isPresent()) {
                return itemHistory;
            }
        }

        if (remoteBranchHeadSupplier != null) {
            try {
                String remoteHead = trimToNull(remoteBranchHeadSupplier.get());
                if (remoteHead != null) {
                    return Optional.of(new CommitResolution(remoteHead, SOURCE_REMOTE_BRANCH, null));
                }
            } catch (RuntimeException ex) {
                log.debug("远端分支提交 SHA 兜底查询失败 jobId={} err={}",
                        job.id(), ex.getClass().getSimpleName());
            }
        }
        return Optional.empty();
    }

    /**
     * 解析任务可继承的元信息（提交 SHA、分支名、基线 SHA），供重试、阶段推进与审批等待回写复用。
     *
     * @param job 源任务
     * @param extraResult 尚未落库的最新结果 Map（如阶段刚完成时传入，可为 null）
     * @param repository 任务仓储（可为 null）
     * @return 继承元信息（各字段允许为 null）
     */
    public static InheritedMetadata resolveInheritedMetadata(
            Job job, Map<String, Object> extraResult, AiRepository repository) {
        if (job == null) {
            return new InheritedMetadata(
                    extractCommitShaFromMap(extraResult),
                    extractBranchFromMap(extraResult),
                    extractBaseShaFromMap(extraResult));
        }

        String branch = firstNonNull(
                extractBranchFromMap(extraResult),
                extractDirectBranch(job));
        String baseSha = firstNonNull(
                extractBaseShaFromMap(extraResult),
                extractDirectBaseSha(job));
        String commitSha = firstNonNull(
                extractCommitShaFromMap(extraResult),
                extractDirectCommitSha(job));

        if (repository != null && (commitSha == null || branch == null || baseSha == null)) {
            Deque<Long> queue = new ArrayDeque<>();
            Set<Long> visited = new HashSet<>();
            visited.add(job.id());
            enqueueUpstreamIds(job, queue, visited);
            int hops = 0;
            while (!queue.isEmpty() && hops < MAX_UPSTREAM_HOPS
                    && (commitSha == null || branch == null || baseSha == null)) {
                long upstreamId = queue.poll();
                hops++;
                Job upstream = safeFindJob(repository, upstreamId);
                if (upstream == null) {
                    continue;
                }
                String upstreamBranch = extractDirectBranch(upstream);
                if (!isBranchCompatible(branch, upstreamBranch)) {
                    // 上游节点明确属于不同分支（例如 retryBranch 换分支前的旧任务），不跨分支继承提交信息
                    continue;
                }
                if (commitSha == null) {
                    commitSha = extractDirectCommitSha(upstream);
                }
                if (branch == null) {
                    branch = upstreamBranch;
                }
                if (baseSha == null) {
                    baseSha = extractDirectBaseSha(upstream);
                }
                enqueueUpstreamIds(upstream, queue, visited);
            }
        }

        if (commitSha == null && repository != null) {
            commitSha = findCommitInItemHistory(job, repository, branch)
                    .map(CommitResolution::commitSha)
                    .orElse(null);
        }
        return new InheritedMetadata(commitSha, branch, baseSha);
    }

    /**
     * 解析任务分支名：依次读取当前任务自身 -> 上游任务链 -> 兜底值。
     *
     * @param job 任务实体
     * @param repository 任务仓储（可为 null）
     * @param fallback 兜底分支名
     * @return 非空分支名或兜底值
     */
    public static String resolveBranch(Job job, AiRepository repository, String fallback) {
        String direct = extractDirectBranch(job);
        if (direct != null) {
            return direct;
        }
        if (job != null && repository != null) {
            Deque<Long> queue = new ArrayDeque<>();
            Set<Long> visited = new HashSet<>();
            visited.add(job.id());
            enqueueUpstreamIds(job, queue, visited);
            int hops = 0;
            while (!queue.isEmpty() && hops < MAX_UPSTREAM_HOPS) {
                long upstreamId = queue.poll();
                hops++;
                Job upstream = safeFindJob(repository, upstreamId);
                if (upstream == null) {
                    continue;
                }
                String branch = extractDirectBranch(upstream);
                if (branch != null) {
                    return branch;
                }
                enqueueUpstreamIds(upstream, queue, visited);
            }
        }
        return fallback;
    }

    /**
     * 解析任务基线 SHA：依次读取当前任务自身 -> 上游任务链。
     *
     * @param job 任务实体
     * @param repository 任务仓储（可为 null）
     * @return 基线 SHA，缺失返回 null
     */
    public static String resolveBaseSha(Job job, AiRepository repository) {
        String direct = extractDirectBaseSha(job);
        if (direct != null) {
            return direct;
        }
        if (job != null && repository != null) {
            Deque<Long> queue = new ArrayDeque<>();
            Set<Long> visited = new HashSet<>();
            visited.add(job.id());
            enqueueUpstreamIds(job, queue, visited);
            int hops = 0;
            while (!queue.isEmpty() && hops < MAX_UPSTREAM_HOPS) {
                long upstreamId = queue.poll();
                hops++;
                Job upstream = safeFindJob(repository, upstreamId);
                if (upstream == null) {
                    continue;
                }
                String baseSha = extractDirectBaseSha(upstream);
                if (baseSha != null) {
                    return baseSha;
                }
                enqueueUpstreamIds(upstream, queue, visited);
            }
        }
        return null;
    }

    private static Optional<CommitResolution> findCommitInUpstreamChain(
            Job job, AiRepository repository, String targetBranch) {
        Deque<Long> queue = new ArrayDeque<>();
        Set<Long> visited = new HashSet<>();
        visited.add(job.id());
        enqueueUpstreamIds(job, queue, visited);
        int hops = 0;
        while (!queue.isEmpty() && hops < MAX_UPSTREAM_HOPS) {
            long upstreamId = queue.poll();
            hops++;
            Job upstream = safeFindJob(repository, upstreamId);
            if (upstream == null) {
                continue;
            }
            String upstreamBranch = extractDirectBranch(upstream);
            if (!isBranchCompatible(targetBranch, upstreamBranch)) {
                continue;
            }
            String sha = extractDirectCommitSha(upstream);
            if (sha != null) {
                return Optional.of(new CommitResolution(sha, SOURCE_UPSTREAM_JOB, upstream.id()));
            }
            enqueueUpstreamIds(upstream, queue, visited);
        }
        return Optional.empty();
    }

    private static Optional<CommitResolution> findCommitInItemHistory(
            Job job, AiRepository repository, String targetBranch) {
        List<Job> history = safeListJobsByItem(repository, job.itemId());
        boolean hasMismatchedBranchCommit = false;
        if (history != null && !history.isEmpty()) {
            CommitResolution sameBranchAnyStatus = null;
            for (Job candidate : history) {
                if (candidate == null || candidate.id() == job.id()) {
                    continue;
                }
                String sha = extractDirectCommitSha(candidate);
                if (sha == null) {
                    continue;
                }
                String candidateBranch = extractDirectBranch(candidate);
                boolean branchMatched = isBranchCompatible(targetBranch, candidateBranch);
                if (!branchMatched) {
                    hasMismatchedBranchCommit = true;
                    continue;
                }
                boolean preferredStatus = candidate.status() == JobStatus.SUCCEEDED
                        || candidate.status() == JobStatus.WAITING_APPROVAL;
                if (preferredStatus) {
                    return Optional.of(new CommitResolution(sha, SOURCE_ITEM_HISTORY, candidate.id()));
                }
                if (sameBranchAnyStatus == null) {
                    sameBranchAnyStatus = new CommitResolution(sha, SOURCE_ITEM_HISTORY, candidate.id());
                }
            }
            if (sameBranchAnyStatus != null) {
                return Optional.of(sameBranchAnyStatus);
            }
        }

        // 若历史记录里已明确只存在其他分支的提交（如换分支重跑后尚未产生新提交），避免跨分支误取旧 CODING SHA
        if (hasMismatchedBranchCommit) {
            return Optional.empty();
        }

        try {
            Optional<String> latestCodingSha = repository.findLatestSucceededCodingSha(job.itemId());
            if (latestCodingSha != null && latestCodingSha.isPresent()) {
                String sha = trimToNull(latestCodingSha.get());
                if (sha != null) {
                    return Optional.of(new CommitResolution(sha, SOURCE_ITEM_HISTORY, null));
                }
            }
        } catch (RuntimeException ex) {
            log.debug("查询工作项最新成功 CODING 提交 SHA 失败 itemId={} err={}",
                    job.itemId(), ex.getClass().getSimpleName());
        }
        return Optional.empty();
    }

    private static boolean isBranchCompatible(String targetBranch, String candidateBranch) {
        return targetBranch == null || candidateBranch == null || targetBranch.equals(candidateBranch);
    }

    private static void enqueueUpstreamIds(Job job, Deque<Long> queue, Set<Long> visited) {
        Map<String, Object> payload = job.payload();
        if (payload == null || payload.isEmpty()) {
            return;
        }
        for (String key : UPSTREAM_JOB_ID_KEYS) {
            Long id = longVal(payload.get(key));
            if (id != null && id > 0 && visited.add(id)) {
                queue.add(id);
            }
        }
    }

    private static Job safeFindJob(AiRepository repository, long jobId) {
        try {
            Optional<Job> opt = repository.findJob(jobId);
            return opt == null ? null : opt.orElse(null);
        } catch (RuntimeException ex) {
            log.debug("回溯上游任务失败 jobId={} err={}", jobId, ex.getClass().getSimpleName());
            return null;
        }
    }

    private static List<Job> safeListJobsByItem(AiRepository repository, long itemId) {
        try {
            return repository.listJobsByItem(itemId, MAX_ITEM_HISTORY_SCAN, 0);
        } catch (RuntimeException ex) {
            log.debug("查询工作项历史任务失败 itemId={} err={}", itemId, ex.getClass().getSimpleName());
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> jobSnapshot(Job job) {
        if (job == null || job.payload() == null) {
            return Map.of();
        }
        Object snap = job.payload().get("progressSnapshot");
        return snap instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static Map<String, Object> nonNullMap(Map<String, Object> map) {
        return map == null ? Map.of() : map;
    }

    private static String firstTrimmed(Map<String, Object> map, String... keys) {
        if (map == null || map.isEmpty()) {
            return null;
        }
        for (String key : keys) {
            Object v = map.get(key);
            if (v == null) {
                continue;
            }
            String s = trimToNull(String.valueOf(v));
            if (s != null) {
                return s;
            }
        }
        return null;
    }

    private static String firstNonNull(String... values) {
        for (String v : values) {
            String trimmed = trimToNull(v);
            if (trimmed != null) {
                return trimmed;
            }
        }
        return null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static Long longVal(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        return null;
    }
}
