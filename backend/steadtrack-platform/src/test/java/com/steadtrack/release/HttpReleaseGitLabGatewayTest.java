package com.steadtrack.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.integration.spi.model.BranchSnapshot;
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
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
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

    record ResponseSpec(int status, String body, String nextPage) {
        ResponseSpec(int status, String body) {
            this(status, body, null);
        }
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
        if (spec.nextPage() != null) {
            exchange.getResponseHeaders().add("X-Next-Page", spec.nextPage());
        }
        byte[] bytes = spec.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(spec.status(), bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Test
    void listBranchesFollowsPaginationAndEncodesProjectPathAndKeyword() {
        when(repository.findProjectWorkspace(102L)).thenReturn(Optional.of(
                new ProjectWorkspaceInfo(102L, "/ws", "git@localhost:team/sub/repo.git", null, "main", "")));
        handlerRef.set((method, path, body) -> path.contains("page=1&")
                ? new ResponseSpec(200, """
                        [{"name":"refs/heads/release/v1","commit":{"id":"abc","tree_id":"def"},"protected":true}]
                        """, "2")
                : new ResponseSpec(200, """
                        [{"name":"release/v2","commit":{"id":"123"},"default":true}]
                        """, ""));

        var result = gateway.listBranches(102L, " release/+& ");
        assertThat(result.defaultBranch()).isEqualTo("release/v2");
        assertThat(result.branches()).containsExactly(
                new BranchSnapshot("release/v1", "abc", "def", true),
                new BranchSnapshot("release/v2", "123", null, false));
        String path = "/api/v4/projects/team%2Fsub%2Frepo/repository/branches?per_page=100&page=";
        assertThat(paths).containsExactly(path + "1&search=release%2F%2B%26", path + "2&search=release%2F%2B%26");
        assertThat(methods).containsExactly("GET", "GET");
        assertThat(tokens.stream().allMatch(SECRET_TOKEN::equals)).isTrue();
    }

    @Test
    void listBranchesBoundsFullPagesWithoutPaginationHeaders() {
        String page = "[" + String.join(",", java.util.Collections.nCopies(100,
                "{\"name\":\"main\",\"commit\":{\"id\":\"abc\"}}")) + "]";
        handlerRef.set((method, path, body) -> new ResponseSpec(200, page));
        assertThat(gateway.listBranches(101L, " ").branches()).hasSize(2000);
        assertThat(paths).hasSize(20);
        assertThat(paths.getLast()).isEqualTo("/api/v4/projects/88/repository/branches?per_page=100&page=20");
    }

    @Test
    void listBranchesRejectsMissingConfigurationOrWorkspace() {
        var noUrl = new HttpReleaseGitLabGateway("", SECRET_TOKEN, null, repository, mapper);
        var noToken = new HttpReleaseGitLabGateway("http://localhost", " ", null, repository, mapper);
        for (var unconfigured : List.of(noUrl, noToken)) {
            assertThatThrownBy(() -> unconfigured.listBranches(101L, null))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("未配置");
        }
        assertThatThrownBy(() -> gateway.listBranches(999L, null))
                .isInstanceOf(BusinessException.class).hasMessageContaining("repositoryUrl");
        assertThat(paths).isEmpty();
    }

    @Test
    void listBranchesRejectsFailedLaterPageWithoutReturningPartialDataOrRemoteDetails() {
        handlerRef.set((method, path, body) -> path.endsWith("page=1")
                ? new ResponseSpec(200, "[{\"name\":\"main\",\"commit\":{\"id\":\"abc\"}}]", "2")
                : new ResponseSpec(403, "{\"message\":\"" + SECRET_TOKEN + "\"}"));
        assertThatThrownBy(() -> gateway.listBranches(101L, null))
                .isInstanceOf(BusinessException.class)
                .hasMessage("查询 GitLab 分支列表失败 HTTP 403");
    }

    @Test
    void listBranchesDistinguishesEmptyRepositoryFromInvalidResponses() {
        handlerRef.set((method, path, body) -> new ResponseSpec(200, "[]"));
        assertThat(gateway.listBranches(101L, null).branches()).isEmpty();
        for (String malformed : List.of("{}", "invalid", "[{\"name\":\"main\"}]")) {
            handlerRef.set((method, path, body) -> new ResponseSpec(200, malformed));
            assertThatThrownBy(() -> gateway.listBranches(101L, null))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("GitLab");
        }
    }

    @Test
    void listBranchesReportsTimeoutWithoutTransportDetails() throws Exception {
        HttpClient client = mock(HttpClient.class);
        when(client.send(any(), any())).thenThrow(new HttpTimeoutException(SECRET_TOKEN));
        var slow = new HttpReleaseGitLabGateway("http://localhost", SECRET_TOKEN, null, repository, mapper, client);
        assertThatThrownBy(() -> slow.listBranches(101L, null))
                .isInstanceOf(BusinessException.class).hasMessage("查询 GitLab 分支列表失败（请求超时）");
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
                return new ResponseSpec(201,
                        "{\"name\":\"release/JI-12-r3\",\"commit\":{\"id\":\"rel999\"}}");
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

    @Test
    void createTagCreatesWhenMissingAndConfirmsTargetCommit() {
        handlerRef.set((method, path, body) -> {
            if ("GET".equals(method) && path.endsWith("/repository/tags/release%2FJI-12-r3")) {
                return new ResponseSpec(404, "{\"message\":\"404 Tag Not Found\"}");
            }
            if ("POST".equals(method) && path.endsWith("/repository/tags")) {
                return new ResponseSpec(201,
                        "{\"name\":\"release/JI-12-r3\",\"commit\":{\"id\":\"rel999\"}}");
            }
            return new ResponseSpec(500, "{}");
        });

        gateway.createTag(101L, "release/JI-12-r3", "rel999", "release tag");

        assertThat(methods).containsExactly("GET", "POST");
        assertThat(paths.get(0)).isEqualTo("/api/v4/projects/88/repository/tags/release%2FJI-12-r3");
        assertThat(bodies.get(1)).contains("\"tag_name\":\"release/JI-12-r3\"")
                .contains("\"ref\":\"rel999\"");
        assertThat(tokens).containsOnly(SECRET_TOKEN);
    }

    @Test
    void createTagConfirmsViaGetWhenPostBodyOmitsCommit() {
        handlerRef.set((method, path, body) -> {
            if ("GET".equals(method) && path.endsWith("/repository/tags/release%2FJI-12-r3")) {
                return paths.size() == 1
                        ? new ResponseSpec(404, "{}")
                        : new ResponseSpec(200, "{\"commit\":{\"id\":\"rel999\"}}");
            }
            if ("POST".equals(method) && path.endsWith("/repository/tags")) {
                return new ResponseSpec(201, "{\"name\":\"release/JI-12-r3\"}");
            }
            return new ResponseSpec(500, "{}");
        });

        gateway.createTag(101L, "release/JI-12-r3", "rel999", "release tag");
        assertThat(methods).containsExactly("GET", "POST", "GET");
    }

    @Test
    void createTagIsIdempotentWhenExistingTagPointsToSameCommit() {
        handlerRef.set((method, path, body) -> new ResponseSpec(200,
                "{\"name\":\"release/JI-12-r3\",\"commit\":{\"id\":\"rel999\"}}"));

        gateway.createTag(101L, "release/JI-12-r3", "REL999", "release tag");

        assertThat(methods).containsExactly("GET");
        assertThat(tokens).containsOnly(SECRET_TOKEN);
    }

    @Test
    void createTagRejectsExistingTagPointingToDifferentCommitWithoutOverwrite() {
        handlerRef.set((method, path, body) -> new ResponseSpec(200,
                "{\"name\":\"release/JI-12-r3\",\"commit\":{\"id\":\"othersha\"}}"));

        assertThatThrownBy(() -> gateway.createTag(101L, "release/JI-12-r3", "rel999", "release tag"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("拒绝覆盖");
        assertThat(methods).containsExactly("GET");
    }

    @Test
    void createTagPropagatesAuthFailureWithoutCreating() {
        handlerRef.set((method, path, body) -> new ResponseSpec(401,
                "{\"message\":\"401 Unauthorized\"}"));

        assertThatThrownBy(() -> gateway.createTag(101L, "release/JI-12-r3", "rel999", "release tag"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("HTTP 401");
        assertThat(methods).containsExactly("GET");
    }

    @Test
    void createTagPropagatesServerErrorOnCreate() {
        handlerRef.set((method, path, body) -> {
            if ("GET".equals(method)) {
                return new ResponseSpec(404, "{}");
            }
            return new ResponseSpec(502, "{\"message\":\"bad gateway\"}");
        });

        assertThatThrownBy(() -> gateway.createTag(101L, "release/JI-12-r3", "rel999", "release tag"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("HTTP 502");
        assertThat(methods).containsExactly("GET", "POST");
    }

    @Test
    void createTagReportsNetworkErrorAndTimeoutWithoutSecrets() throws Exception {
        HttpClient network = mock(HttpClient.class);
        when(network.send(any(), any())).thenThrow(
                new java.net.ConnectException("connect failed " + SECRET_TOKEN));
        var offline = new HttpReleaseGitLabGateway("http://127.0.0.1:1", SECRET_TOKEN, null,
                repository, mapper, network);
        assertThatThrownBy(() -> offline.createTag(101L, "release/JI-12-r3", "rel999", "msg"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    assertThat(ex.getMessage()).contains("网络或 TLS 错误");
                    assertThat(ex.getMessage()).doesNotContain(SECRET_TOKEN);
                });

        HttpClient timeout = mock(HttpClient.class);
        when(timeout.send(any(), any())).thenThrow(new HttpTimeoutException(SECRET_TOKEN));
        var slow = new HttpReleaseGitLabGateway("http://127.0.0.1:1", SECRET_TOKEN, null,
                repository, mapper, timeout);
        assertThatThrownBy(() -> slow.createTag(101L, "release/JI-12-r3", "rel999", "msg"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    assertThat(ex.getMessage()).contains("请求超时");
                    assertThat(ex.getMessage()).doesNotContain(SECRET_TOKEN);
                });
    }

    @Test
    void createTagRedactsTokenFromCreateFailureBody() {
        handlerRef.set((method, path, body) -> {
            if ("GET".equals(method)) {
                return new ResponseSpec(404, "{}");
            }
            return new ResponseSpec(400, "{\"message\":[\"invalid token " + SECRET_TOKEN + "\"]}");
        });

        assertThatThrownBy(() -> gateway.createTag(101L, "release/JI-12-r3", "rel999", "msg"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    assertThat(ex.getMessage()).contains("***");
                    assertThat(ex.getMessage()).doesNotContain(SECRET_TOKEN);
                });
    }
}
