// SPDX-License-Identifier: MIT
package com.steadtrack.release.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.util.TlsHttpClients;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.integration.spi.model.BranchSnapshot;
import com.steadtrack.release.domain.ReleaseEnums.MergeStrategy;
import com.steadtrack.release.repository.ReleaseQueueRepository;
import com.steadtrack.release.repository.ReleaseQueueRepository.ProjectWorkspaceInfo;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 基于 GitLab REST API v4 的联合迭代发布网关实现。
 *
 * <p>安全与不变量约束：</p>
 * <ul>
 *   <li>复用 {@link TlsHttpClients} 加载企业自定义 CA，不修改 JVM 全局 truststore；</li>
 *   <li>访问令牌仅置于 {@code PRIVATE-TOKEN} 请求头，所有日志、异常与返回信息均严格脱敏；</li>
 *   <li>受保护主干分支禁止删除；合并支持 {@code expectedSourceSha} 与 {@code treeSha} 一致性校验。</li>
 * </ul>
 */
@Service
public class HttpReleaseGitLabGateway implements ReleaseGitLabGateway {

    private static final Logger log = LoggerFactory.getLogger(HttpReleaseGitLabGateway.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final int BRANCH_PAGE_SIZE = 100;
    private static final int MAX_BRANCH_PAGES = 20;
    // 分页共用超时预算，避免慢仓库在前端请求超时后继续占用工作线程。
    private static final Duration BRANCH_LIST_TIMEOUT = Duration.ofSeconds(12);

    private static final Set<String> CONFLICT_DETAILED_STATUSES = Set.of(
            "conflict", "cannot_be_merged", "cannot_be_merged_recheck",
            "not_mergeable", "broken_status");
    private static final Set<String> AMBIGUOUS_CONFLICT_STATUSES = Set.of(
            "checking", "unchecked");
    private static final Set<String> PIPELINE_PENDING_STATUSES = Set.of(
            "ci_still_running", "ci_must_pass", "merge_when_pipeline_succeeds");
    private static final Set<String> PROTECTED_TRUNK_BRANCHES = Set.of(
            "main", "master", "develop", "release", "prod", "production");

    private final String gitlabBaseUrl;
    private final String gitlabToken;
    private final String gitlabCaCert;
    private final ReleaseQueueRepository repository;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    /**
     * Spring 自动装配构造函数，兼容 {@code steadtrack.release.*} 与历史 {@code steadtrack.ai.merge.*} 配置键。
     *
     * @param gitlabBaseUrl GitLab 基础地址
     * @param gitlabToken GitLab 访问令牌
     * @param gitlabCaCert 企业自定义 CA 证书路径（可空）
     * @param repository 发布队列仓库（用于解析项目工作区映射）
     * @param objectMapper JSON 序列化器
     */
    @Autowired
    public HttpReleaseGitLabGateway(
            @Value("${steadtrack.release.gitlab-base-url:${steadtrack.ai.merge.gitlab-base-url:}}")
            String gitlabBaseUrl,
            @Value("${steadtrack.release.gitlab-token:${steadtrack.ai.merge.gitlab-token:}}")
            String gitlabToken,
            @Value("${steadtrack.release.gitlab-ca-cert:${steadtrack.ai.merge.gitlab-ca-cert:}}")
            String gitlabCaCert,
            ReleaseQueueRepository repository,
            ObjectMapper objectMapper) {
        this(gitlabBaseUrl, gitlabToken, gitlabCaCert, repository, objectMapper, null);
    }

    /**
     * 支持注入自定义 {@link HttpClient} 的构造函数（便于单元测试与扩展）。
     */
    public HttpReleaseGitLabGateway(
            String gitlabBaseUrl,
            String gitlabToken,
            String gitlabCaCert,
            ReleaseQueueRepository repository,
            ObjectMapper objectMapper,
            HttpClient customHttpClient) {
        this.gitlabBaseUrl = trimToNull(gitlabBaseUrl);
        this.gitlabToken = trimToNull(gitlabToken);
        this.gitlabCaCert = trimToNull(gitlabCaCert);
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.httpClient = customHttpClient != null ? customHttpClient : buildHttpClient();
    }

    private HttpClient buildHttpClient() {
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT);
        if (gitlabCaCert != null) {
            builder = TlsHttpClients.applyCaCert(builder, gitlabCaCert);
        }
        return builder.build();
    }

    /**
     * 目标分支 HEAD 与树哈希一致性校验结果。
     */
    public record TargetVerificationResult(
            boolean matched,
            String remoteHeadSha,
            String remoteTreeSha,
            ErrorCode errorCode,
            String message) {

        public static TargetVerificationResult ok(String remoteHeadSha, String remoteTreeSha) {
            return new TargetVerificationResult(true, remoteHeadSha, remoteTreeSha, null, null);
        }

        public static TargetVerificationResult mismatch(ErrorCode errorCode, String remoteHeadSha,
                String remoteTreeSha, String message) {
            return new TargetVerificationResult(false, remoteHeadSha, remoteTreeSha,
                    errorCode, message);
        }
    }

    /**
     * 规范化分支名称：移除 {@code refs/heads/} 前缀并去首尾空白。
     *
     * @param branchName 原始分支名或引用
     * @return 规范化短分支名
     */
    public static String normalizeBranchName(String branchName) {
        if (branchName == null) {
            return null;
        }
        String trimmed = branchName.trim();
        if (trimmed.startsWith("refs/heads/")) {
            trimmed = trimmed.substring("refs/heads/".length());
        }
        return trimmed.isBlank() ? null : trimmed;
    }

    /**
     * 从 Git 仓库 URL 提取 GitLab 项目路径（如 {@code group/sub/repo}）。
     *
     * @param repositoryUrl 仓库 URL
     * @return GitLab 项目路径，解析失败返回 {@code null}
     */
    public static String projectPathFromRepositoryUrl(String repositoryUrl) {
        if (repositoryUrl == null || repositoryUrl.isBlank()) {
            return null;
        }
        String url = repositoryUrl.trim();
        if (url.endsWith(".git")) {
            url = url.substring(0, url.length() - 4);
        }
        String path = null;
        int scheme = url.indexOf("://");
        if (scheme >= 0) {
            int slash = url.indexOf('/', scheme + 3);
            path = slash >= 0 ? url.substring(slash + 1) : null;
        } else {
            int colon = url.indexOf(':');
            if (colon >= 0) {
                path = url.substring(colon + 1);
            }
        }
        if (path == null) {
            return null;
        }
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path.isBlank() ? null : path;
    }

    /**
     * GitLab 网关是否已完成基础配置。
     *
     * @return {@code true} 表示已配置 URL 与 Token
     */
    public boolean isConfigured() {
        return gitlabBaseUrl != null && gitlabToken != null;
    }

    // ------------------------------------------------------------------
    // ReleaseGitLabGateway 接口实现
    // ------------------------------------------------------------------

    @Override
    public BranchList listBranches(long projectId, String keyword) {
        String pid = requireConfiguredAndProject(projectId);
        String search = trimToNull(keyword);
        String path = "/projects/" + pid + "/repository/branches?per_page=" + BRANCH_PAGE_SIZE;
        String filter = search == null ? "" : "&search=" + encodeQuery(search);
        List<BranchSnapshot> branches = new ArrayList<>();
        String defaultBranch = null;
        long deadline = System.nanoTime() + BRANCH_LIST_TIMEOUT.toNanos();
        for (int page = 1; page <= MAX_BRANCH_PAGES; page++) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR, "查询 GitLab 分支列表超时");
            }
            HttpResult res = send("GET", path + "&page=" + page + filter, null, Duration.ofNanos(remaining));
            if (res.isTransportError()) {
                throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR,
                        "查询 GitLab 分支列表失败（" + res.transportError() + "）");
            }
            if (!res.ok()) {
                throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR,
                        "查询 GitLab 分支列表失败 HTTP " + res.status());
            }
            JsonNode items = readTree(res.body());
            if (items == null || !items.isArray() || items.size() > BRANCH_PAGE_SIZE) {
                throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR, "GitLab 分支列表响应格式无效");
            }
            for (JsonNode item : items) {
                String name = normalizeBranchName(item.path("name").textValue());
                JsonNode commit = item.path("commit");
                String headSha = trimToNull(commit.path("id").textValue());
                if (name == null || headSha == null) {
                    throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR, "GitLab 分支名称或 HEAD SHA 缺失");
                }
                if (item.path("default").asBoolean()) {
                    defaultBranch = name;
                }
                branches.add(new BranchSnapshot(name, headSha, extractTreeSha(commit),
                        item.path("protected").asBoolean()));
            }
            // 代理可能移除 GitLab 分页头，此时以不满一页为结束标志。
            if (res.nextPage() == null ? items.size() < BRANCH_PAGE_SIZE : res.nextPage().isBlank()) {
                break;
            }
        }
        return new BranchList(defaultBranch, List.copyOf(branches));
    }

    @Override
    public String getBranchHeadSha(long projectId, String branchName) {
        String normalized = normalizeBranchName(branchName);
        if (!isConfigured() || normalized == null) {
            return null;
        }
        String pid = resolveGitLabProjectId(projectId);
        if (pid == null) {
            return null;
        }
        HttpResult res = send("GET", "/projects/" + pid + "/repository/branches/"
                + encodePath(normalized), null);
        if (res.isTransportError()) {
            log.warn("查询 GitLab 分支 HEAD 传输失败 projectId={} branch={} err={}",
                    projectId, normalized, res.transportError());
            return null;
        }
        if (!res.ok()) {
            return null;
        }
        JsonNode node = readTree(res.body());
        if (node == null) {
            return null;
        }
        return trimToNull(text(node.path("commit"), "id"));
    }

    @Override
    public String getCommitTreeSha(long projectId, String commitSha) {
        String sha = trimToNull(commitSha);
        if (!isConfigured() || sha == null) {
            return null;
        }
        String pid = resolveGitLabProjectId(projectId);
        if (pid == null) {
            return null;
        }
        HttpResult res = send("GET", "/projects/" + pid + "/repository/commits/"
                + encodePath(sha), null);
        if (res.isTransportError()) {
            log.warn("查询 GitLab 提交树哈希传输失败 projectId={} commitSha={} err={}",
                    projectId, abbreviate(sha), res.transportError());
            return null;
        }
        if (!res.ok()) {
            return null;
        }
        JsonNode node = readTree(res.body());
        return extractTreeSha(node);
    }

    @Override
    public BranchInfo createBranch(long projectId, String branchName, String refSha) {
        String normalized = normalizeBranchName(branchName);
        String ref = normalizeBranchName(refSha);
        if (normalized == null || ref == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "创建分支名称或起点 SHA 不能为空");
        }
        String pid = requireConfiguredAndProject(projectId);
        ObjectNode body = objectMapper.createObjectNode();
        body.put("branch", normalized);
        body.put("ref", ref);
        HttpResult res = send("POST", "/projects/" + pid + "/repository/branches", body.toString());
        if (!res.ok()) {
            throw gitlabFailure("创建分支 " + normalized + " 失败", res);
        }
        JsonNode node = readTree(res.body());
        if (node == null) {
            throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR,
                    "GitLab 创建分支返回体无法解析");
        }
        JsonNode commitNode = node.path("commit");
        String headSha = trimToNull(text(commitNode, "id"));
        String treeSha = extractTreeSha(commitNode);
        return new BranchInfo(
                Optional.ofNullable(trimToNull(text(node, "name"))).orElse(normalized),
                headSha,
                treeSha,
                node.path("protected").asBoolean(false));
    }

    @Override
    public void deleteBranch(long projectId, String branchName) {
        String normalized = normalizeBranchName(branchName);
        if (normalized == null) {
            return;
        }
        if (isProtectedTrunkBranch(normalized)) {
            throw new BusinessException(ErrorCode.RELEASE_BRANCH_PROTECTED,
                    "禁止删除受保护主干分支：" + normalized);
        }
        if (!isConfigured()) {
            return;
        }
        String pid = resolveGitLabProjectId(projectId);
        if (pid == null) {
            return;
        }
        HttpResult res = send("DELETE", "/projects/" + pid + "/repository/branches/"
                + encodePath(normalized), null);
        if (res.status() == 404) {
            return;
        }
        if (!res.ok()) {
            throw gitlabFailure("删除临时分支 " + normalized + " 失败", res);
        }
    }

    @Override
    public MrInfo findMergeRequest(long projectId, String sourceBranch, String targetBranch) {
        String src = normalizeBranchName(sourceBranch);
        String target = normalizeBranchName(targetBranch);
        if (!isConfigured() || src == null || target == null) {
            return null;
        }
        String pid = resolveGitLabProjectId(projectId);
        if (pid == null) {
            return null;
        }
        String path = "/projects/" + pid + "/merge_requests?state=opened&source_branch="
                + encodeQuery(src) + "&target_branch=" + encodeQuery(target);
        HttpResult res = send("GET", path, null);
        if (!res.ok()) {
            return null;
        }
        JsonNode arr = readTree(res.body());
        if (arr == null || !arr.isArray() || arr.isEmpty()) {
            return null;
        }
        return toMrInfo(arr.get(0));
    }

    @Override
    public CreateMrResult createMergeRequest(CreateMrCommand command) {
        if (command == null) {
            return CreateMrResult.failed("创建 MR 参数为空");
        }
        if (!isConfigured()) {
            return CreateMrResult.failed("GitLab 未配置（gitlab-base-url/gitlab-token）");
        }
        String src = normalizeBranchName(command.sourceBranch());
        String target = normalizeBranchName(command.targetBranch());
        if (src == null || target == null) {
            return CreateMrResult.failed("源分支或目标分支不能为空");
        }
        if (src.equals(target)) {
            return CreateMrResult.failed("源分支与目标分支相同");
        }
        String pid = resolveGitLabProjectId(command.projectId());
        if (pid == null) {
            return CreateMrResult.failed("项目未配置 GitLab projectId/repositoryUrl");
        }
        MrInfo existing = findMergeRequest(command.projectId(), src, target);
        if (existing != null) {
            return CreateMrResult.ok(existing, false);
        }
        ObjectNode body = objectMapper.createObjectNode();
        body.put("source_branch", src);
        body.put("target_branch", target);
        String safeTitle = Optional.ofNullable(trimToNull(command.title()))
                .orElse(src + " -> " + target);
        body.put("title", truncate(safeTitle, 200));
        body.put("description", truncate(
                command.description() == null ? "" : command.description(), 8000));
        body.put("remove_source_branch", command.removeSourceBranch());

        HttpResult res = send("POST", "/projects/" + pid + "/merge_requests", body.toString());
        if (res.ok()) {
            MrInfo created = toMrInfo(readTree(res.body()));
            if (created != null) {
                return CreateMrResult.ok(created, true);
            }
            return CreateMrResult.failed("GitLab 创建 MR 返回格式无效");
        }
        if (res.status() == 409) {
            MrInfo after = findMergeRequest(command.projectId(), src, target);
            if (after != null) {
                return CreateMrResult.ok(after, false);
            }
        }
        return CreateMrResult.failed(buildSafeHttpErrorMessage("GitLab 创建 MR 失败", res));
    }

    /**
     * 创建或复用 Merge Request 的别名便捷方法。
     *
     * @param command 创建 MR 参数
     * @return 创建/复用结果
     */
    public CreateMrResult createOrGetMergeRequest(CreateMrCommand command) {
        return createMergeRequest(command);
    }

    @Override
    public void closeMergeRequest(long projectId, long mrIid, String note) {
        if (!isConfigured() || mrIid <= 0L) {
            return;
        }
        String pid = resolveGitLabProjectId(projectId);
        if (pid == null) {
            return;
        }
        try {
            String safeNote = trimToNull(note);
            if (safeNote != null) {
                ObjectNode noteBody = objectMapper.createObjectNode();
                noteBody.put("body", truncate(safeNote, 4000));
                send("POST", "/projects/" + pid + "/merge_requests/" + mrIid + "/notes",
                        noteBody.toString());
            }
            ObjectNode closeBody = objectMapper.createObjectNode();
            closeBody.put("state_event", "close");
            send("PUT", "/projects/" + pid + "/merge_requests/" + mrIid, closeBody.toString());
        } catch (RuntimeException ex) {
            log.warn("关闭 GitLab MR 失败 projectId={} mrIid={} err={} msg={}",
                    projectId, mrIid, ex.getClass().getSimpleName(), safeErrorMessage(ex));
        }
    }

    @Override
    public MergeResult mergeMergeRequest(MergeMrCommand command) {
        if (command == null) {
            return failedMerge("合并参数为空");
        }
        if (!isConfigured()) {
            return failedMerge("GitLab 未配置");
        }
        String pid = resolveGitLabProjectId(command.projectId());
        if (pid == null) {
            return failedMerge("项目未配置 GitLab projectId/repositoryUrl");
        }
        HttpResult mrRes = send("GET", "/projects/" + pid + "/merge_requests/" + command.mrIid(),
                null);
        if (mrRes.isTransportError()) {
            return failedMerge("查询 MR !" + command.mrIid() + " 失败（网络或 TLS）："
                    + mrRes.transportError());
        }
        JsonNode mr = mrRes.ok() ? readTree(mrRes.body()) : null;
        if (mr == null) {
            return failedMerge("MR !" + command.mrIid() + " 不存在或不可读取（HTTP "
                    + mrRes.status() + "）");
        }
        String expectedSha = trimToNull(command.expectedSourceSha());
        String currentMrSha = trimToNull(text(mr, "sha"));
        if (expectedSha != null && currentMrSha != null
                && !expectedSha.equalsIgnoreCase(currentMrSha)) {
            return new MergeResult(MergeResultStatus.SHA_MISMATCH, List.of(), false,
                    text(mr, "detailed_merge_status"), null, null,
                    "MR 源提交 SHA 已变化，期望 " + abbreviate(expectedSha)
                            + " 实际 " + abbreviate(currentMrSha));
        }
        MergeResult pre = classifyMrNode(command.projectId(), pid, command.mrIid(), mr);
        if (pre.status() == MergeResultStatus.MERGED
                || pre.status() == MergeResultStatus.CONFLICT) {
            return pre;
        }
        if (pre.status() == MergeResultStatus.PIPELINE_PENDING
                && !command.mergeWhenPipelineSucceeds()) {
            return pre;
        }

        ObjectNode body = objectMapper.createObjectNode();
        if (expectedSha != null) {
            body.put("sha", expectedSha);
        }
        body.put("squash", command.mergeStrategy() == MergeStrategy.SQUASH);
        body.put("should_remove_source_branch", command.removeSourceBranch());
        body.put("remove_source_branch", command.removeSourceBranch());
        body.put("merge_when_pipeline_succeeds", command.mergeWhenPipelineSucceeds());
        String commitMessage = trimToNull(command.commitMessage());
        if (commitMessage != null) {
            if (command.mergeStrategy() == MergeStrategy.SQUASH) {
                body.put("squash_commit_message", truncate(commitMessage, 2000));
            } else {
                body.put("merge_commit_message", truncate(commitMessage, 2000));
            }
        }

        HttpResult res = send("PUT", "/projects/" + pid + "/merge_requests/" + command.mrIid()
                + "/merge", body.toString());
        if (res.status() == 409) {
            String detail = gitlabErrorDetail(res.body());
            if (detail != null && detail.toLowerCase(Locale.ROOT).contains("sha")) {
                return new MergeResult(MergeResultStatus.SHA_MISMATCH, List.of(), false,
                        null, null, null, truncate("SHA 不匹配: " + detail, 500));
            }
        }
        if (res.ok()) {
            JsonNode merged = readTree(res.body());
            if (merged != null) {
                MergeResult fromResp = classifyMrNode(command.projectId(), pid, command.mrIid(),
                        merged);
                if (fromResp.status() == MergeResultStatus.MERGED
                        || fromResp.status() == MergeResultStatus.CONFLICT
                        || fromResp.status() == MergeResultStatus.PIPELINE_PENDING) {
                    return fromResp;
                }
            }
        }

        HttpResult afterRes = send("GET", "/projects/" + pid + "/merge_requests/" + command.mrIid(),
                null);
        JsonNode after = afterRes.ok() ? readTree(afterRes.body()) : null;
        if (after != null) {
            MergeResult reclassified = classifyMrNode(command.projectId(), pid, command.mrIid(),
                    after);
            if (reclassified.status() == MergeResultStatus.MERGED
                    || reclassified.status() == MergeResultStatus.CONFLICT
                    || reclassified.status() == MergeResultStatus.PIPELINE_PENDING) {
                return reclassified;
            }
        }
        return failedMerge(buildSafeHttpErrorMessage("GitLab 合并失败", res));
    }

    @Override
    public void createTag(long projectId, String tagName, String refSha, String message) {
        String safeTag = trimToNull(tagName);
        String safeRef = trimToNull(refSha);
        if (safeTag == null || safeRef == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Tag 名称与目标提交不能为空");
        }
        String pid = requireConfiguredAndProject(projectId);
        String tagPath = "/projects/" + pid + "/repository/tags/" + encodePath(safeTag);
        HttpResult existingRes = send("GET", tagPath, null);
        if (existingRes.status() != 404) {
            if (!existingRes.ok()) {
                throw gitlabFailure("查询标签 " + safeTag + " 失败", existingRes);
            }
            String existingSha = tagCommitSha(existingRes.body());
            if (safeRef.equalsIgnoreCase(existingSha)) {
                return;
            }
            throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR,
                    "标签 " + safeTag + " 已存在且指向其他提交（" + abbreviate(existingSha)
                            + "），拒绝覆盖");
        }
        ObjectNode body = objectMapper.createObjectNode();
        body.put("tag_name", safeTag);
        body.put("ref", safeRef);
        String safeMsg = trimToNull(message);
        if (safeMsg != null) {
            body.put("message", truncate(safeMsg, 1000));
        }
        HttpResult res = send("POST", "/projects/" + pid + "/repository/tags", body.toString());
        if (!res.ok()) {
            // 并发创建场景：若远端此时已存在同提交标签则视为幂等成功，否则原样抛错。
            if (res.status() == 400 || res.status() == 409) {
                HttpResult raceRes = send("GET", tagPath, null);
                if (raceRes.ok()) {
                    String raceSha = tagCommitSha(raceRes.body());
                    if (safeRef.equalsIgnoreCase(raceSha)) {
                        return;
                    }
                    if (raceSha != null) {
                        throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR,
                                "标签 " + safeTag + " 已存在且指向其他提交（" + abbreviate(raceSha)
                                        + "），拒绝覆盖");
                    }
                }
            }
            throw gitlabFailure("创建标签 " + safeTag + " 失败", res);
        }
        String createdSha = tagCommitSha(res.body());
        if (createdSha == null) {
            HttpResult confirmRes = send("GET", tagPath, null);
            if (!confirmRes.ok()) {
                throw gitlabFailure("确认标签 " + safeTag + " 失败", confirmRes);
            }
            createdSha = tagCommitSha(confirmRes.body());
        }
        if (createdSha == null) {
            throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR,
                    "无法确认标签 " + safeTag + " 指向的提交");
        }
        if (!safeRef.equalsIgnoreCase(createdSha)) {
            throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR,
                    "标签 " + safeTag + " 创建后指向 " + abbreviate(createdSha) + "，与预期提交不一致");
        }
    }

    private String tagCommitSha(String body) {
        JsonNode node = readTree(body);
        if (node == null) {
            return null;
        }
        return trimToNull(text(node.path("commit"), "id"));
    }

    @Override
    public List<FileDiffEntry> getFileDiff(long projectId, String fromSha, String toSha) {
        String from = trimToNull(fromSha);
        String to = trimToNull(toSha);
        if (!isConfigured() || from == null || to == null) {
            return List.of();
        }
        String pid = resolveGitLabProjectId(projectId);
        if (pid == null) {
            return List.of();
        }
        String path = "/projects/" + pid + "/repository/compare?from="
                + encodeQuery(from) + "&to=" + encodeQuery(to);
        HttpResult res = send("GET", path, null);
        if (!res.ok()) {
            if (res.isTransportError()) {
                log.warn("查询 GitLab Compare Diff 传输失败 projectId={} err={}",
                        projectId, res.transportError());
            }
            return List.of();
        }
        JsonNode root = readTree(res.body());
        if (root == null) {
            return List.of();
        }
        JsonNode diffs = root.path("diffs");
        if (!diffs.isArray()) {
            return List.of();
        }
        List<FileDiffEntry> entries = new ArrayList<>();
        for (JsonNode d : diffs) {
            entries.add(new FileDiffEntry(
                    text(d, "old_path"),
                    text(d, "new_path"),
                    d.path("new_file").asBoolean(false),
                    d.path("deleted_file").asBoolean(false),
                    d.path("renamed_file").asBoolean(false),
                    text(d, "diff")));
        }
        return entries;
    }

    /**
     * 查询两个提交间差异列表的别名便捷方法。
     *
     * @param projectId 项目 ID
     * @param fromSha 基准提交 SHA
     * @param toSha 目标提交 SHA
     * @return 文件差异条目列表
     */
    public List<FileDiffEntry> getCompareDiff(long projectId, String fromSha, String toSha) {
        return getFileDiff(projectId, fromSha, toSha);
    }

    /**
     * 原子发布前校验远端目标分支最新 HEAD 与提交树哈希是否与已冻结快照严格一致。
     *
     * @param projectId 项目 ID
     * @param branchName 目标基线分支
     * @param expectedHeadSha 期望的远端 HEAD SHA（可空）
     * @param expectedTreeSha 期望的树对象 SHA（可空）
     * @return 一致性校验结果
     */
    public TargetVerificationResult verifyTargetBranchHeadAndTree(long projectId, String branchName,
            String expectedHeadSha, String expectedTreeSha) {
        if (!isConfigured()) {
            return TargetVerificationResult.ok(expectedHeadSha, expectedTreeSha);
        }
        String remoteHead = getBranchHeadSha(projectId, branchName);
        if (remoteHead == null) {
            return TargetVerificationResult.mismatch(ErrorCode.RELEASE_GITLAB_ERROR, null, null,
                    "无法查询远端基线分支 HEAD：" + branchName);
        }
        String expectedHead = trimToNull(expectedHeadSha);
        if (expectedHead != null && !expectedHead.equalsIgnoreCase(remoteHead)) {
            return TargetVerificationResult.mismatch(ErrorCode.RELEASE_BASE_SHA_DRIFT,
                    remoteHead, null,
                    "目标基线分支已前进：期望 " + abbreviate(expectedHead)
                            + "，远端当前为 " + abbreviate(remoteHead));
        }
        String expectedTree = trimToNull(expectedTreeSha);
        if (expectedTree != null) {
            String remoteTree = getCommitTreeSha(projectId, remoteHead);
            if (remoteTree != null && !expectedTree.equalsIgnoreCase(remoteTree)) {
                return TargetVerificationResult.mismatch(ErrorCode.RELEASE_TREE_SHA_MISMATCH,
                        remoteHead, remoteTree,
                        "目标提交树哈希不匹配：期望 " + abbreviate(expectedTree)
                                + "，实际 " + abbreviate(remoteTree));
            }
            return TargetVerificationResult.ok(remoteHead, remoteTree);
        }
        return TargetVerificationResult.ok(remoteHead, null);
    }

    // ------------------------------------------------------------------
    // 内部辅助
    // ------------------------------------------------------------------

    private String requireConfiguredAndProject(long projectId) {
        if (!isConfigured()) {
            throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR,
                    "GitLab 未配置（gitlab-base-url/gitlab-token）");
        }
        String pid = resolveGitLabProjectId(projectId);
        if (pid == null) {
            throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR,
                    "项目未配置 GitLab projectId 或 repositoryUrl");
        }
        return pid;
    }

    private String resolveGitLabProjectId(long projectId) {
        Optional<ProjectWorkspaceInfo> wsOpt = repository.findProjectWorkspace(projectId);
        if (wsOpt.isEmpty()) {
            return null;
        }
        ProjectWorkspaceInfo ws = wsOpt.get();
        String gid = trimToNull(ws.gitlabProjectId());
        if (gid != null) {
            return encodePath(gid);
        }
        String path = projectPathFromRepositoryUrl(ws.repositoryUrl());
        return path == null ? null : encodePath(path);
    }

    private MergeResult classifyMrNode(long projectId, String pid, long mrIid, JsonNode node) {
        boolean hasConflicts = node.path("has_conflicts").asBoolean(false);
        String dms = text(node, "detailed_merge_status");
        String state = text(node, "state");
        String mergeCommit = trimToNull(text(node, "merge_commit_sha"));
        MergeResultStatus status = classify(hasConflicts, dms, state, mergeCommit);
        List<String> files = status == MergeResultStatus.CONFLICT
                ? fetchConflictFiles(pid, mrIid) : List.of();
        String mergeTreeSha = extractTreeSha(node);
        if (mergeTreeSha == null && status == MergeResultStatus.MERGED && mergeCommit != null) {
            mergeTreeSha = getCommitTreeSha(projectId, mergeCommit);
        }
        String message = status == MergeResultStatus.FAILED
                ? "MR 状态 " + (dms == null ? String.valueOf(state) : dms) : null;
        return new MergeResult(status, files, hasConflicts, dms, mergeCommit, mergeTreeSha, message);
    }

    /**
     * 根据 GitLab MR 字段分类合并状态：merged &gt; conflict &gt; pipeline_pending &gt; failed。
     */
    public static MergeResultStatus classify(boolean hasConflicts, String detailedMergeStatus,
            String state, String mergeCommitSha) {
        if ("merged".equalsIgnoreCase(state)
                || (mergeCommitSha != null && !mergeCommitSha.isBlank())) {
            return MergeResultStatus.MERGED;
        }
        String dms = detailedMergeStatus == null ? "" : detailedMergeStatus.trim().toLowerCase(Locale.ROOT);
        if (hasConflicts || CONFLICT_DETAILED_STATUSES.contains(dms)
                || (AMBIGUOUS_CONFLICT_STATUSES.contains(dms) && hasConflicts)) {
            return MergeResultStatus.CONFLICT;
        }
        if (!hasConflicts && PIPELINE_PENDING_STATUSES.contains(dms)) {
            return MergeResultStatus.PIPELINE_PENDING;
        }
        return MergeResultStatus.FAILED;
    }

    private List<String> fetchConflictFiles(String pid, long mrIid) {
        HttpResult res = send("GET", "/projects/" + pid + "/merge_requests/" + mrIid + "/changes",
                null);
        if (!res.ok()) {
            return List.of();
        }
        JsonNode root = readTree(res.body());
        if (root == null) {
            return List.of();
        }
        List<String> files = new ArrayList<>();
        JsonNode changes = root.path("changes");
        if (changes.isArray()) {
            for (JsonNode ch : changes) {
                if (ch.path("conflict").asBoolean(false)) {
                    String path = text(ch, "new_path");
                    if (path == null) {
                        path = text(ch, "old_path");
                    }
                    if (path != null) {
                        files.add(path);
                    }
                }
            }
        }
        return files;
    }

    private MrInfo toMrInfo(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        long iid = node.path("iid").asLong(0L);
        if (iid <= 0L) {
            return null;
        }
        return new MrInfo(
                iid,
                text(node, "web_url"),
                text(node, "state"),
                text(node, "source_branch"),
                text(node, "target_branch"),
                trimToNull(text(node, "sha")),
                node.path("has_conflicts").asBoolean(false),
                text(node, "detailed_merge_status"));
    }

    private static String extractTreeSha(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        for (String field : List.of("merge_tree_sha", "tree_id", "tree_sha")) {
            String value = trimToNull(text(node, field));
            if (value != null) {
                return value;
            }
        }
        JsonNode treeNode = node.get("tree");
        if (treeNode != null && !treeNode.isNull()) {
            if (treeNode.isTextual()) {
                return trimToNull(treeNode.asText());
            }
            if (treeNode.isObject()) {
                return trimToNull(text(treeNode, "id"));
            }
        }
        return null;
    }

    private static boolean isProtectedTrunkBranch(String normalizedBranch) {
        String lower = normalizedBranch.toLowerCase(Locale.ROOT);
        return PROTECTED_TRUNK_BRANCHES.contains(lower);
    }

    private BusinessException gitlabFailure(String prefix, HttpResult res) {
        return new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR,
                buildSafeHttpErrorMessage(prefix, res));
    }

    private String buildSafeHttpErrorMessage(String prefix, HttpResult res) {
        String msg;
        if (res.isTransportError()) {
            msg = prefix + "（网络或 TLS）：" + res.transportError();
        } else if (res.ok()) {
            msg = prefix;
        } else {
            String detail = gitlabErrorDetail(res.body());
            msg = prefix + " HTTP " + res.status() + (detail == null ? "" : ": " + detail);
        }
        return redactToken(truncate(msg, 500));
    }

    private String gitlabErrorDetail(String body) {
        JsonNode node = readTree(body);
        if (node == null) {
            return null;
        }
        JsonNode msg = node.path("message");
        if (msg.isTextual()) {
            return redactToken(trimToNull(msg.asText()));
        }
        if (msg.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode part : msg) {
                if (!sb.isEmpty()) {
                    sb.append("; ");
                }
                sb.append(part.asText(""));
            }
            return redactToken(trimToNull(sb.toString()));
        }
        return redactToken(trimToNull(text(node, "error")));
    }

    private HttpResult send(String method, String path, String jsonBody) {
        return send(method, path, jsonBody, REQUEST_TIMEOUT);
    }

    private HttpResult send(String method, String path, String jsonBody, Duration timeout) {
        if (gitlabBaseUrl == null || gitlabToken == null) {
            return new HttpResult(0, null, "gitlab-base-url 或 gitlab-token 未配置");
        }
        String normalizedBase = gitlabBaseUrl.endsWith("/")
                ? gitlabBaseUrl.substring(0, gitlabBaseUrl.length() - 1) : gitlabBaseUrl;
        String url = normalizedBase + "/api/v4" + path;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(timeout)
                    .header("PRIVATE-TOKEN", gitlabToken)
                    .header("Accept", "application/json");
            if (jsonBody != null) {
                builder.header("Content-Type", "application/json");
                builder.method(method, HttpRequest.BodyPublishers.ofString(jsonBody,
                        StandardCharsets.UTF_8));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }
            HttpResponse<String> response = httpClient.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new HttpResult(response.statusCode(), response.body(), null,
                    response.headers().firstValue("X-Next-Page").orElse(null));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new HttpResult(0, null, "请求被中断");
        } catch (HttpTimeoutException ex) {
            return new HttpResult(0, null, "请求超时");
        } catch (Exception ex) {
            // 异常原文可能包含配置地址、认证头或查询参数。
            log.warn("GitLab 请求失败 method={} err={}", method, ex.getClass().getSimpleName());
            return new HttpResult(0, null, "网络或 TLS 错误");
        }
    }

    private String safeErrorMessage(Throwable ex) {
        if (ex == null) {
            return null;
        }
        Throwable root = ex;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String raw = root.getMessage() != null && !root.getMessage().isBlank()
                ? root.getMessage() : ex.getMessage();
        return redactToken(truncate(trimToNull(raw), 240));
    }

    private String redactToken(String text) {
        if (text == null || gitlabToken == null) {
            return text;
        }
        return text.replace(gitlabToken, "***");
    }

    private JsonNode readTree(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(body);
        } catch (Exception ex) {
            return null;
        }
    }

    private static MergeResult failedMerge(String message) {
        return new MergeResult(MergeResultStatus.FAILED, List.of(), false, null, null, null,
                message);
    }

    private static String text(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        return trimToNull(v.asText());
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }

    private static String abbreviate(String sha) {
        if (sha == null) {
            return "null";
        }
        return sha.length() <= 10 ? sha : sha.substring(0, 10);
    }

    private static String encodePath(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String encodeQuery(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private record HttpResult(int status, String body, String transportError, String nextPage) {
        HttpResult(int status, String body, String transportError) {
            this(status, body, transportError, null);
        }

        boolean ok() {
            return status >= 200 && status < 300;
        }

        boolean isTransportError() {
            return status == 0;
        }
    }
}
