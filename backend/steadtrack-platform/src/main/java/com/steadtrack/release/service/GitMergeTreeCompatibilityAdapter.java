// SPDX-License-Identifier: MIT
package com.steadtrack.release.service;

import com.steadtrack.release.repository.ReleaseQueueRepository;
import com.steadtrack.release.repository.ReleaseQueueRepository.ProjectWorkspaceInfo;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * {@link ReleaseResolutionCompatibilityPort} 的真实只读适配器。
 *
 * <p>复用项目 workspace 中的本地 Git 仓库，执行只读 {@code git merge-tree --write-tree}
 * 判断成员 {@code effective_sha} 能否干净合入新基线 {@code base_sha}。全程不创建分支、提交、
 * 合并或推送，也不访问远端仓库。</p>
 *
 * <p>判定：退出码 0 → COMPATIBLE；退出码 1 → INCOMPATIBLE；workspace 缺失、命令不可用、
 * 超时、非法输入或其它退出码 → UNKNOWN（编排层按保守策略重置）。日志与 detail 不输出
 * 完整本地路径、令牌或证书内容。</p>
 */
@Service
public class GitMergeTreeCompatibilityAdapter implements ReleaseResolutionCompatibilityPort {

    private static final Logger log =
            LoggerFactory.getLogger(GitMergeTreeCompatibilityAdapter.class);
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_DETAIL_LENGTH = 160;

    private final ReleaseQueueRepository repository;
    private final Duration timeout;
    private final CommandRunner commandRunner;

    /** 进程执行结果（退出码与脱敏后的输出摘要）。 */
    public record CommandResult(int exitCode, String output) {
    }

    /** 可替换的命令执行器，便于测试超时/调用失败。 */
    @FunctionalInterface
    public interface CommandRunner {
        CommandResult run(Path workspace, String baseSha, String effectiveSha, Duration timeout)
                throws IOException, InterruptedException, java.util.concurrent.TimeoutException;
    }

    @Autowired
    public GitMergeTreeCompatibilityAdapter(ReleaseQueueRepository repository,
            @Value("${steadtrack.release.resolution-compatibility.timeout-seconds:15}")
            int timeoutSeconds,
            @Value("${steadtrack.release.resolution-compatibility.git-command:git}")
            String gitCommand) {
        this(repository, Duration.ofSeconds(timeoutSeconds > 0 ? timeoutSeconds : 15),
                defaultRunner(gitCommand));
    }

    /** 测试构造函数：注入自定义执行器与超时。 */
    public GitMergeTreeCompatibilityAdapter(ReleaseQueueRepository repository, Duration timeout,
            CommandRunner commandRunner) {
        this.repository = repository;
        this.timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        this.commandRunner = commandRunner == null ? defaultRunner("git") : commandRunner;
    }

    private static CommandRunner defaultRunner(String gitCommand) {
        String executable = gitCommand == null || gitCommand.isBlank() ? "git" : gitCommand.trim();
        return (workspace, baseSha, effectiveSha, timeout) -> {
            List<String> command = new ArrayList<>(List.of(
                    executable, "-C", workspace.toString(),
                    "merge-tree", "--write-tree", "--no-messages", baseSha, effectiveSha));
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            builder.environment().put("GIT_TERMINAL_PROMPT", "0");
            builder.environment().put("GIT_ASKPASS", "echo");
            builder.environment().put("GIT_SSH_COMMAND", "false");
            Process process = builder.start();
            boolean finished;
            try {
                finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                process.destroyForcibly();
                throw ex;
            }
            if (!finished) {
                process.destroyForcibly();
                throw new java.util.concurrent.TimeoutException("git merge-tree timed out");
            }
            String output = new String(process.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
            return new CommandResult(process.exitValue(), output);
        };
    }

    @Override
    public CompatibilityResult checkCompatibility(CompatibilityRequest request) {
        if (request == null || blank(request.baseSha()) || blank(request.effectiveSha())) {
            return unknown("兼容性探测请求缺少 baseSha 或 effectiveSha");
        }
        Optional<ProjectWorkspaceInfo> wsOpt = request.projectId() <= 0
                ? Optional.empty() : repository.findProjectWorkspace(request.projectId());
        String workspacePath = wsOpt.map(ProjectWorkspaceInfo::workspacePath)
                .map(String::trim).orElse(null);
        if (workspacePath == null || workspacePath.isEmpty()) {
            return unknown("项目未配置本地工作区，无法执行只读 merge-tree 探测");
        }
        Path workspace = Path.of(workspacePath);
        if (!Files.isDirectory(workspace)) {
            log.warn("resolution compatibility probe skipped: workspace missing projectId={}",
                    request.projectId());
            return unknown("项目本地工作区不存在，无法执行只读 merge-tree 探测");
        }
        try {
            CommandResult result = commandRunner.run(workspace,
                    request.baseSha().trim(), request.effectiveSha().trim(), timeout);
            if (result == null) {
                return unknown("merge-tree 探测无有效结果");
            }
            int exit = result.exitCode();
            if (exit == 0) {
                log.info("resolution compatibility compatible projectId={} mergeOrder={}",
                        request.projectId(), request.mergeOrder());
                return new CompatibilityResult(CompatibilityStatus.COMPATIBLE,
                        "merge-tree 干净合入");
            }
            if (exit == 1) {
                log.info("resolution compatibility conflict projectId={} mergeOrder={}",
                        request.projectId(), request.mergeOrder());
                return new CompatibilityResult(CompatibilityStatus.INCOMPATIBLE,
                        "merge-tree 检测到冲突");
            }
            log.warn("resolution compatibility probe failed projectId={} exit={}",
                    request.projectId(), exit);
            return unknown("merge-tree 探测返回非预期状态（exit=" + exit + "）");
        } catch (java.util.concurrent.TimeoutException ex) {
            log.warn("resolution compatibility probe timeout projectId={}",
                    request.projectId());
            return unknown("merge-tree 探测超时");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return unknown("merge-tree 探测被中断");
        } catch (IOException ex) {
            log.warn("resolution compatibility probe io error projectId={} type={}",
                    request.projectId(), ex.getClass().getSimpleName());
            return unknown("merge-tree 探测调用失败（" + ex.getClass().getSimpleName() + "）");
        } catch (RuntimeException ex) {
            log.warn("resolution compatibility probe unexpected error projectId={} type={}",
                    request.projectId(), ex.getClass().getSimpleName());
            return unknown("merge-tree 探测异常（" + ex.getClass().getSimpleName() + "）");
        }
    }

    private static CompatibilityResult unknown(String detail) {
        String trimmed = detail.length() > MAX_DETAIL_LENGTH
                ? detail.substring(0, MAX_DETAIL_LENGTH) : detail;
        return new CompatibilityResult(CompatibilityStatus.UNKNOWN, trimmed);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
