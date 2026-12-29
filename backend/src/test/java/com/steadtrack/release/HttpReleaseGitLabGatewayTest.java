package com.steadtrack.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.release.domain.ReleaseEnums.MergeStrategy;
import com.steadtrack.release.gateway.HttpReleaseGitLabGateway;
import com.steadtrack.release.gateway.HttpReleaseGitLabGateway.TargetVerificationResult;
import com.steadtrack.release.repository.ReleaseQueueRepository;
import com.steadtrack.release.repository.ReleaseQueueRepository.ProjectWorkspaceInfo;
import com.steadtrack.release.spi.ReleaseGitLabGateway.BranchInfo;
import com.steadtrack.release.spi.ReleaseGitLabGateway.CreateMrCommand;
import com.steadtrack.release.spi.ReleaseGitLabGateway.CreateMrResult;
import com.steadtrack.release.spi.ReleaseGitLabGateway.FileDiffEntry;
import com.steadtrack.release.spi.ReleaseGitLabGateway.MergeMrCommand;
import com.steadtrack.release.spi.ReleaseGitLabGateway.MergeResult;
import com.steadtrack.release.spi.ReleaseGitLabGateway.MergeResultStatus;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link HttpReleaseGitLabGateway} 单元测试。
 */
class HttpReleaseGitLabGatewayTest {

    private static final String SECRET_TOKEN = "glpat-super-secret-release-token-999";

    private HttpServer server;
    private ReleaseQueueRepository repository;
    private HttpReleaseGitLabGateway gateway;
    private final ObjectMapper mapper = new ObjectMapper();

    private final List<String> methods = new ArrayList<>();
    private final List<String> paths = new ArrayList<>();
    private final List<String> bodies = new ArrayList<>();
    private final List<String> tokens = new ArrayList<>();
    private final AtomicReference<Handler> handlerRef = new AtomicReference<>();

    @FunctionalInterface
    interface Handler {
        ResponseSpec handle(String method, String path, String body);
    }

    record ResponseSpec(int status, String body) {
    }

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v4/", this::dispatch);
        server.start();

        repository = mock(ReleaseQueueRepository.class);
        when(repository.findProjectWorkspace(101L)).thenReturn(Optional.of(
                new ProjectWorkspaceInfo(101L, "/ws",
                        "https://gitlab.example.com/team/steadtrack.git", "88", "main", "")));

        gateway = new HttpReleaseGitLabGateway(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                SECRET_TOKEN,
                null,
                repository,
                mapper,
                null);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void dispatch(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().toString();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        methods.add(method);
        paths.add(path);
        bodies.add(body);
        tokens.add(exchange.getRequestHeaders().getFirst("PRIVATE-TOKEN"));

        ResponseSpec spec = handlerRef.get().handle(method, path, body);
        byte[] bytes = spec.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(spec.status(), bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Test
    void getBranchHeadShaAndCommitTreeShaNormalizesRefPrefix() {
        handlerRef.set((method, path, body) -> {
            if (path.endsWith("/repository/branches/main")) {
                return new ResponseSpec(200, "{\"name\":\"main\",\"commit\":{\"id\":\"abc1234567\"}}");
            }
            if (path.endsWith("/repository/commits/abc1234567")) {
                return new ResponseSpec(200, "{\"id\":\"abc1234567\",\"tree_id\":\"tree998877\"}");
            }
            return new ResponseSpec(404, "{}");
        });

        String headSha = gateway.getBranchHeadSha(101L, "refs/heads/main");
        String treeSha = gateway.getCommitTreeSha(101L, headSha);

        assertThat(headSha).isEqualTo("abc1234567");
        assertThat(treeSha).isEqualTo("tree998877");
        assertThat(tokens).containsOnly(SECRET_TOKEN);
    }

    @Test
    void createBranchAndProtectTrunkBranchesOnDelete() {
        handlerRef.set((method, path, body) -> new ResponseSpec(201,
                "{\"name\":\"integration/ji-12/r1\",\"protected\":false,"
                        + "\"commit\":{\"id\":\"head111\",\"tree_id\":\"tree111\"}}"));

        BranchInfo created = gateway.createBranch(101L, "refs/heads/integration/ji-12/r1", "base000");
        assertThat(created.name()).isEqualTo("integration/ji-12/r1");
        assertThat(created.headSha()).isEqualTo("head111");
        assertThat(created.treeSha()).isEqualTo("tree111");

        assertThatThrownBy(() -> gateway.deleteBranch(101L, "refs/heads/main"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.RELEASE_BRANCH_PROTECTED);

        handlerRef.set((method, path, body) -> new ResponseSpec(204, ""));
        gateway.deleteBranch(101L, "integration/ji-12/r1");
        assertThat(methods).containsExactly("POST", "DELETE");
    }

    @Test
    void createOrGetMergeRequestReusesExistingOnConflict() {
        handlerRef.set((method, path, body) -> {
            if ("GET".equals(method) && paths.stream().filter(p -> p.contains("merge_requests")).count() == 1) {
                return new ResponseSpec(200, "[]");
            }
            if ("POST".equals(method)) {
                return new ResponseSpec(409, "{\"message\":[\"Already exists\"]}");
            }
            return new ResponseSpec(200,
                    "[{\"iid\":215,\"web_url\":\"https://gitlab.example.com/mr/215\","
                            + "\"state\":\"opened\",\"source_branch\":\"integration/ji-12/r3\","
                            + "\"target_branch\":\"main\",\"sha\":\"head333\","
                            + "\"has_conflicts\":false,\"detailed_merge_status\":\"mergeable\"}]");
        });

        CreateMrResult result = gateway.createOrGetMergeRequest(new CreateMrCommand(
                101L, "integration/ji-12/r3", "refs/heads/main", "JI-12 r3", "desc", false));

        assertThat(result.success()).isTrue();
        assertThat(result.created()).isFalse();
        assertThat(result.mr().iid()).isEqualTo(215L);
        assertThat(methods).containsExactly("GET", "POST", "GET");
    }

    @Test
    void mergeMergeRequestHandlesSquashAndTreeShaAndCloseAndTagAndDiff() throws IOException {
        handlerRef.set((method, path, body) -> {
            if ("GET".equals(method) && path.contains("/merge_requests/215")) {
                return new ResponseSpec(200,
                        "{\"iid\":215,\"state\":\"opened\",\"sha\":\"head333\","
                                + "\"has_conflicts\":false,\"detailed_merge_status\":\"mergeable\"}");
            }
            if ("PUT".equals(method) && path.endsWith("/merge_requests/215/merge")) {
                return new ResponseSpec(200,
                        "{\"iid\":215,\"state\":\"merged\",\"merge_commit_sha\":\"rel999\","
                                + "\"merge_tree_sha\":\"tree9988\",\"has_conflicts\":false}");
            }
            if ("POST".equals(method) && path.endsWith("/repository/tags")) {
                return new ResponseSpec(201, "{\"name\":\"release/JI-12-r3\"}");
            }
            if ("POST".equals(method) && path.endsWith("/merge_requests/214/notes")) {
                return new ResponseSpec(201, "{\"id\":1}");
            }
            if ("PUT".equals(method) && path.endsWith("/merge_requests/214")) {
                return new ResponseSpec(200, "{\"iid\":214,\"state\":\"closed\"}");
            }
            if ("GET".equals(method) && path.contains("/repository/compare")) {
                return new ResponseSpec(200,
                        "{\"diffs\":[{\"old_path\":\"a.java\",\"new_path\":\"a.java\","
                                + "\"new_file\":false,\"deleted_file\":false,"
                                + "\"renamed_file\":false,\"diff\":\"@@ -1 +1 @@\"}]}");
            }
            return new ResponseSpec(404, "{}");
        });

        MergeResult mergeResult = gateway.mergeMergeRequest(new MergeMrCommand(
                101L, 215L, "head333", MergeStrategy.SQUASH, false, "Release JI-12", false));
        assertThat(mergeResult.status()).isEqualTo(MergeResultStatus.MERGED);
        assertThat(mergeResult.mergeCommitSha()).isEqualTo("rel999");
        assertThat(mergeResult.mergeTreeSha()).isEqualTo("tree9988");

        JsonNode mergeBody = mapper.readTree(bodies.get(1));
        assertThat(mergeBody.path("squash").asBoolean()).isTrue();
        assertThat(mergeBody.path("sha").asText()).isEqualTo("head333");

        gateway.createTag(101L, "release/JI-12-r3", "rel999", "release tag");
        gateway.closeMergeRequest(101L, 214L, "superseded by r3");
        List<FileDiffEntry> diffs = gateway.getCompareDiff(101L, "base000", "rel999");
        assertThat(diffs).hasSize(1);
        assertThat(diffs.get(0).newPath()).isEqualTo("a.java");
    }

    @Test
    void verifyTargetBranchHeadAndTreeDetectsDriftAndTreeMismatch() {
        handlerRef.set((method, path, body) -> {
            if (path.endsWith("/repository/branches/main")) {
                return new ResponseSpec(200, "{\"commit\":{\"id\":\"remote_sha_2\"}}");
            }
            if (path.endsWith("/repository/commits/remote_sha_2")) {
                return new ResponseSpec(200, "{\"id\":\"remote_sha_2\",\"tree_id\":\"actual_tree\"}");
            }
            return new ResponseSpec(404, "{}");
        });

        TargetVerificationResult drifted = gateway.verifyTargetBranchHeadAndTree(
                101L, "refs/heads/main", "expected_sha_1", "actual_tree");
        assertThat(drifted.matched()).isFalse();
        assertThat(drifted.errorCode()).isEqualTo(ErrorCode.RELEASE_BASE_SHA_DRIFT);

        TargetVerificationResult treeMismatch = gateway.verifyTargetBranchHeadAndTree(
                101L, "refs/heads/main", "remote_sha_2", "expected_other_tree");
        assertThat(treeMismatch.matched()).isFalse();
        assertThat(treeMismatch.errorCode()).isEqualTo(ErrorCode.RELEASE_TREE_SHA_MISMATCH);

        TargetVerificationResult matched = gateway.verifyTargetBranchHeadAndTree(
                101L, "refs/heads/main", "remote_sha_2", "actual_tree");
        assertThat(matched.matched()).isTrue();
    }

    @Test
    void redactsSecretTokenFromAllErrorMessages() {
        handlerRef.set((method, path, body) -> new ResponseSpec(500,
                "{\"message\":\"invalid credential " + SECRET_TOKEN + " rejected\"}"));

        assertThatThrownBy(() -> gateway.createTag(101L, "release/JI-12-r1", "sha1", "msg"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    assertThat(ex.getMessage()).doesNotContain(SECRET_TOKEN);
                    assertThat(ex.getMessage()).contains("***");
                });
    }
}
