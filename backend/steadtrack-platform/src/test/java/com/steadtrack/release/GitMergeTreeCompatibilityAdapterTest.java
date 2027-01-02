package com.steadtrack.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.steadtrack.release.repository.ReleaseQueueRepository;
import com.steadtrack.release.repository.ReleaseQueueRepository.ProjectWorkspaceInfo;
import com.steadtrack.release.service.GitMergeTreeCompatibilityAdapter;
import com.steadtrack.release.service.GitMergeTreeCompatibilityAdapter.CommandResult;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort.CompatibilityRequest;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort.CompatibilityResult;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort.CompatibilityStatus;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link GitMergeTreeCompatibilityAdapter} 测试：本地临时 git 仓库 + mock 仓库配置。
 */
class GitMergeTreeCompatibilityAdapterTest {

    @TempDir
    Path tempDir;

    private Path repo;
    private ReleaseQueueRepository repository;
    private String cleanBase;
    private String cleanEffective;
    private String conflictBase;
    private String conflictEffective;

    @BeforeEach
    void setUp() throws Exception {
        repo = tempDir.resolve("repo");
        Files.createDirectories(repo);
        git("init", "-b", "main");
        git("config", "user.email", "test@example.invalid");
        git("config", "user.name", "Test User");

        // 初始提交
        Files.writeString(repo.resolve("a.txt"), "base-a\n", StandardCharsets.UTF_8);
        Files.writeString(repo.resolve("b.txt"), "base-b\n", StandardCharsets.UTF_8);
        git("add", ".");
        git("commit", "-m", "base");
        String root = git("rev-parse", "HEAD").trim();

        // 干净场景：effective 只改 b.txt；新基线只改 a.txt
        git("checkout", "-b", "clean-effective");
        Files.writeString(repo.resolve("b.txt"), "changed-b\n", StandardCharsets.UTF_8);
        git("commit", "-am", "effective change b");
        cleanEffective = git("rev-parse", "HEAD").trim();
        git("checkout", "main");
        Files.writeString(repo.resolve("a.txt"), "base-a-v2\n", StandardCharsets.UTF_8);
        git("commit", "-am", "base change a");
        cleanBase = git("rev-parse", "HEAD").trim();

        // 冲突场景：effective 与新基线都改 a.txt 同一行
        git("checkout", "-b", "conflict-effective", root);
        Files.writeString(repo.resolve("a.txt"), "effective-a\n", StandardCharsets.UTF_8);
        git("commit", "-am", "effective change a");
        conflictEffective = git("rev-parse", "HEAD").trim();
        git("checkout", "main");
        Files.writeString(repo.resolve("a.txt"), "base-a-conflict\n", StandardCharsets.UTF_8);
        git("commit", "-am", "base change a conflict");
        conflictBase = git("rev-parse", "HEAD").trim();

        repository = mock(ReleaseQueueRepository.class);
        when(repository.findProjectWorkspace(7L)).thenReturn(Optional.of(
                new ProjectWorkspaceInfo(7L, repo.toString(),
                        "https://gitlab.example.com/team/repo.git", "1", "main", "")));
    }

    private String git(String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("-C");
        command.add(repo.toString());
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
        int exit = process.waitFor();
        if (exit != 0) {
            throw new IllegalStateException("git " + List.of(args) + " failed: " + output);
        }
        return output;
    }

    private CompatibilityRequest request(String base, String effective) {
        return new CompatibilityRequest(7L, base, effective, List.of("a.txt"), 1);
    }

    @Test
    void cleanMergeIsCompatible() {
        GitMergeTreeCompatibilityAdapter adapter = new GitMergeTreeCompatibilityAdapter(
                repository, Duration.ofSeconds(15), null);
        CompatibilityResult result = adapter.checkCompatibility(
                request(cleanBase, cleanEffective));
        assertThat(result.status()).isEqualTo(CompatibilityStatus.COMPATIBLE);
        assertThat(result.detail()).doesNotContain(repo.toString());
    }

    @Test
    void overlappingChangeIsIncompatible() {
        GitMergeTreeCompatibilityAdapter adapter = new GitMergeTreeCompatibilityAdapter(
                repository, Duration.ofSeconds(15), null);
        CompatibilityResult result = adapter.checkCompatibility(
                request(conflictBase, conflictEffective));
        assertThat(result.status()).isEqualTo(CompatibilityStatus.INCOMPATIBLE);
    }

    @Test
    void commandFailureReturnsUnknownWithRedactedDetail() {
        GitMergeTreeCompatibilityAdapter adapter = new GitMergeTreeCompatibilityAdapter(
                repository, Duration.ofSeconds(15),
                (workspace, base, effective, timeout) -> {
                    throw new IOException("boom at " + workspace);
                });
        CompatibilityResult result = adapter.checkCompatibility(
                request(cleanBase, cleanEffective));
        assertThat(result.status()).isEqualTo(CompatibilityStatus.UNKNOWN);
        assertThat(result.detail()).doesNotContain(repo.toString());
        assertThat(result.detail()).doesNotContain("boom");
    }

    @Test
    void timeoutReturnsUnknown() {
        GitMergeTreeCompatibilityAdapter adapter = new GitMergeTreeCompatibilityAdapter(
                repository, Duration.ofSeconds(1),
                (workspace, base, effective, timeout) -> {
                    throw new TimeoutException("timed out");
                });
        CompatibilityResult result = adapter.checkCompatibility(
                request(cleanBase, cleanEffective));
        assertThat(result.status()).isEqualTo(CompatibilityStatus.UNKNOWN);
        assertThat(result.detail()).contains("超时");
    }

    @Test
    void nonZeroUnexpectedExitAndMissingWorkspaceReturnUnknown() {
        GitMergeTreeCompatibilityAdapter failingExit = new GitMergeTreeCompatibilityAdapter(
                repository, Duration.ofSeconds(5),
                (workspace, base, effective, timeout) -> new CommandResult(128, "fatal"));
        assertThat(failingExit.checkCompatibility(request(cleanBase, cleanEffective)).status())
                .isEqualTo(CompatibilityStatus.UNKNOWN);

        when(repository.findProjectWorkspace(8L)).thenReturn(Optional.empty());
        GitMergeTreeCompatibilityAdapter missingWorkspace = new GitMergeTreeCompatibilityAdapter(
                repository, Duration.ofSeconds(5), null);
        CompatibilityResult missing = missingWorkspace.checkCompatibility(
                new CompatibilityRequest(8L, cleanBase, cleanEffective, List.of(), 1));
        assertThat(missing.status()).isEqualTo(CompatibilityStatus.UNKNOWN);
    }
}
