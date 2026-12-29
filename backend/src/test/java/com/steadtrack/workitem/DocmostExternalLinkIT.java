package com.steadtrack.workitem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import com.steadtrack.workitem.service.DocmostClient;
import com.steadtrack.workitem.service.ExternalLinkSyncService;
import com.steadtrack.workitem.service.ExternalLinkTitleResolver;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Docmost 自动外链集成测试（STEADTRACK-33）：创建 / PATCH / 恢复同步、事件与权限、
 * 异步标题解析、失败不阻塞与退避重试、并发幂等、存量回填。
 *
 * <p>仅 mock {@link DocmostClient}（真实 HTTP 协议由 DocmostClientTest 覆盖），
 * 保留默认 {@code https://docmost.example.com} 白名单，不访问任何真实 Docmost 服务。</p>
 */
@TestPropertySource(properties = "steadtrack.docmost.retry-interval-ms=3600000")
class DocmostExternalLinkIT extends ApiTestSupport {

    private static final String PASSWORD = "Secret@12345";
    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final AtomicInteger PAGE_SEQ = new AtomicInteger(100_000);

    @MockitoBean
    private DocmostClient docmostClient;

    @Autowired
    private ExternalLinkSyncService syncService;

    @Autowired
    private ExternalLinkTitleResolver titleResolver;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private String cachedAdminToken;
    private Long cachedAdminId;

    // ------------------------------------------------------------------
    // 1. 创建三类工作项触发同步、回退/真实标题、事件与代码块忽略
    // ------------------------------------------------------------------

    @Test
    void createSyncsAndResolvesDocmostLinksForAllItemTypes() throws Exception {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        stubTitleSuccess();

        String reqId = newPageId("a");
        String codeId = newPageId("c");
        String fencedId = newPageId("f");
        String reqDesc = "[需求详细设计](https://docmost.example.com/s/product/p/design-" + reqId
                + "?tab=overview#intro)\n"
                + "重复出现 https://docmost.example.com/s/product/p/design-" + reqId + "#other\n"
                + "行内 `https://docmost.example.com/p/code-" + codeId + "` 忽略\n"
                + "```md\nhttps://docmost.example.com/p/fenced-" + fencedId + "\n```\n";
        JsonNode requirement = createItem(token, key,
                payload("REQUIREMENT", "需求单", reqDesc));
        String reqKey = requirement.path("itemKey").asText();

        JsonNode reqLinks = waitForAllLinks(token, reqKey, 1, "RESOLVED", 8000);
        JsonNode reqLink = reqLinks.get(0);
        String expectedReqUrl = "https://docmost.example.com/s/product/p/design-" + reqId
                + "?tab=overview";
        assertLink(reqLink, reqId, expectedReqUrl, "真实标题-" + reqId, "RESOLVED");

        JsonNode reqEvent = lastEventForField(token, reqKey, "external_link");
        assertThat(reqEvent).isNotNull();
        assertThat(reqEvent.path("oldValue").isNull()).isTrue();
        JsonNode reqAdded = eventJson(reqEvent, "newValue").path("added");
        assertThat(reqAdded).hasSize(1);
        assertThat(reqAdded.get(0).path("externalId").asText()).isEqualTo(reqId);
        assertThat(reqAdded.get(0).path("url").asText()).isEqualTo(expectedReqUrl);
        assertThat(parseActorId(reqEvent)).isEqualTo(adminId());

        String bugId = newPageId("b");
        JsonNode bug = createItem(token, key, payload("BUG", "缺陷单",
                "<https://docmost.example.com/docs/bug/p/bug-" + bugId + ">"));
        String bugKey = bug.path("itemKey").asText();
        JsonNode bugLink = waitForAllLinks(token, bugKey, 1, "RESOLVED", 8000).get(0);
        assertLink(bugLink, bugId, "https://docmost.example.com/docs/bug/p/bug-" + bugId,
                "真实标题-" + bugId, "RESOLVED");

        String taskId = newPageId("d");
        JsonNode task = createItem(token, key, payload("TASK", "任务单",
                "任务文档 docmost.example.com/p/task-" + taskId + "。"));
        String taskKey = task.path("itemKey").asText();
        JsonNode taskLink = waitForAllLinks(token, taskKey, 1, "RESOLVED", 8000).get(0);
        assertLink(taskLink, taskId, "https://docmost.example.com/p/task-" + taskId,
                "真实标题-" + taskId, "RESOLVED");
    }

    // ------------------------------------------------------------------
    // 2. PATCH 仅描述实际变化时 diff：增删、去重、不碰手工/其它系统、事件
    // ------------------------------------------------------------------

    @Test
    void patchDiffsDescriptionLinksAndPreservesManualAndOtherSystemLinks() throws Exception {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        stubTitleSuccess();

        String idA = newPageId("a");
        String idB = newPageId("b");
        String idC = newPageId("c");
        String descAB = "[文档A](https://docmost.example.com/p/doc-a-" + idA + ")\n"
                + "[文档B](https://docmost.example.com/p/doc-b-" + idB + ")";
        JsonNode created = createItem(token, key, payload("TASK", "描述变更", descAB));
        String itemKey = created.path("itemKey").asText();
        long version = created.path("version").asLong();
        long itemId = itemId(itemKey);
        waitForLink(token, itemKey, idA, "RESOLVED", 8000);
        waitForLink(token, itemKey, idB, "RESOLVED", 8000);

        insertExternalLink(itemId, "docmost", "document", "manual-keep-1",
                "https://docmost.example.com/p/manual-manual-keep-1", "手工文档",
                "{\"source\":\"MANUAL\"}");
        insertExternalLink(itemId, "github", "pull_request", "pr-42",
                "https://github.example.com/o/r/pull/42", "PR 42", "{}");

        // 仅改标题：描述未变，不同步、不写 external_link 事件
        long eventsBeforeTitlePatch = countExternalLinkEvents(itemId);
        ResponseEntity<String> titlePatch = patchItem(token, itemKey, etag(version),
                Map.of("title", "只改标题"));
        assertThat(titlePatch.getStatusCode()).as(titlePatch.getBody())
                .isEqualTo(HttpStatus.OK);
        version = body(titlePatch).path("data").path("version").asLong();
        assertThat(countExternalLinkEvents(itemId)).isEqualTo(eventsBeforeTitlePatch);
        assertThat(externalLinksData(token, itemKey)).hasSize(4);

        // 改描述：移除 A，保留 B（锚文本更新），新增 C
        String descBC = "[文档B2](https://docmost.example.com/p/doc-b-" + idB + ")\n"
                + "[文档C](https://docmost.example.com/p/doc-c-" + idC + ")";
        ResponseEntity<String> descPatch = patchItem(token, itemKey, etag(version),
                Map.of("description", descBC));
        assertThat(descPatch.getStatusCode()).as(descPatch.getBody())
                .isEqualTo(HttpStatus.OK);
        version = body(descPatch).path("data").path("version").asLong();
        waitForLink(token, itemKey, idC, "RESOLVED", 8000);

        JsonNode afterPatch = externalLinksData(token, itemKey);
        Map<String, JsonNode> byExt = indexByExternalId(afterPatch);
        assertThat(byExt.keySet()).containsExactlyInAnyOrder(
                idB, idC, "manual-keep-1", "pr-42");
        assertThat(byExt.get(idB).path("title").asText()).isEqualTo("真实标题-" + idB);
        assertThat(byExt.get(idC).path("title").asText()).isEqualTo("真实标题-" + idC);
        assertThat(byExt.get("manual-keep-1").path("url").asText())
                .isEqualTo("https://docmost.example.com/p/manual-manual-keep-1");

        JsonNode diffEvent = lastEventForField(token, itemKey, "external_link");
        assertThat(diffEvent).isNotNull();
        JsonNode removed = eventJson(diffEvent, "oldValue").path("removed");
        assertThat(removed).hasSize(1);
        assertThat(removed.get(0).path("externalId").asText()).isEqualTo(idA);
        assertThat(removed.get(0).path("url").asText())
                .isEqualTo("https://docmost.example.com/p/doc-a-" + idA);
        JsonNode added = eventJson(diffEvent, "newValue").path("added");
        assertThat(added).hasSize(1);
        assertThat(added.get(0).path("externalId").asText()).isEqualTo(idC);
        assertThat(parseActorId(diffEvent)).isEqualTo(adminId());

        // 重复保存相同描述：幂等，无新事件、无重复行
        long eventsAfterDiff = countExternalLinkEvents(itemId);
        long rowsAfterDiff = countExternalLinks(itemId);
        ResponseEntity<String> samePatch = patchItem(token, itemKey, etag(version),
                Map.of("description", descBC));
        assertThat(samePatch.getStatusCode()).as(samePatch.getBody())
                .isEqualTo(HttpStatus.OK);
        version = body(samePatch).path("data").path("version").asLong();
        assertThat(countExternalLinkEvents(itemId)).isEqualTo(eventsAfterDiff);
        assertThat(countExternalLinks(itemId)).isEqualTo(rowsAfterDiff);
        assertThat(externalLinksData(token, itemKey)).hasSize(4);

        // 手工同 externalId 占位：同步绝不覆盖或重复创建
        String occupiedId = newPageId("e");
        insertExternalLink(itemId, "docmost", "document", occupiedId,
                "https://docmost.example.com/p/occupied-" + occupiedId, "手工占位",
                "{\"source\":\"MANUAL\"}");
        String descWithOccupied = descBC + "\n[自动占位](https://docmost.example.com/p/doc-e-"
                + occupiedId + ")";
        ResponseEntity<String> occupiedPatch = patchItem(token, itemKey, etag(version),
                Map.of("description", descWithOccupied));
        assertThat(occupiedPatch.getStatusCode()).as(occupiedPatch.getBody())
                .isEqualTo(HttpStatus.OK);
        version = body(occupiedPatch).path("data").path("version").asLong();
        Map<String, JsonNode> afterOccupied = indexByExternalId(
                externalLinksData(token, itemKey));
        assertThat(afterOccupied).hasSize(5);
        JsonNode occupied = afterOccupied.get(occupiedId);
        assertThat(occupied.path("title").asText()).isEqualTo("手工占位");
        assertThat(occupied.path("source").asText()).isEqualTo("MANUAL");
        assertThat(occupied.path("url").asText())
                .isEqualTo("https://docmost.example.com/p/occupied-" + occupiedId);
        assertThat(countAutoLinksForExternalId(itemId, occupiedId)).isZero();

        // 删除后再次写回：重新创建并异步解析
        String descWithA = descWithOccupied + "\n[文档A](https://docmost.example.com/p/doc-a-"
                + idA + ")";
        ResponseEntity<String> readdPatch = patchItem(token, itemKey, etag(version),
                Map.of("description", descWithA));
        assertThat(readdPatch.getStatusCode()).as(readdPatch.getBody())
                .isEqualTo(HttpStatus.OK);
        JsonNode readded = waitForLink(token, itemKey, idA, "RESOLVED", 8000);
        assertThat(readded.path("title").asText()).isEqualTo("真实标题-" + idA);
        JsonNode readdEvent = lastEventForField(token, itemKey, "external_link");
        assertThat(eventJson(readdEvent, "newValue").path("added").get(0)
                .path("externalId").asText()).isEqualTo(idA);
    }

    // ------------------------------------------------------------------
    // 3. 恢复（restore）触发同步，重新补回缺失自动外链
    // ------------------------------------------------------------------

    @Test
    void restoreResyncsDescriptionAndRecreatesMissingAutoLink() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        stubTitleSuccess();

        String pageId = newPageId("r");
        JsonNode created = createItem(token, key, payload("TASK", "恢复同步",
                "[恢复文档](https://docmost.example.com/p/restore-" + pageId + ")"));
        String itemKey = created.path("itemKey").asText();
        long version = created.path("version").asLong();
        long itemId = itemId(itemKey);
        waitForLink(token, itemKey, pageId, "RESOLVED", 8000);

        ResponseEntity<String> deleted = deleteItem(token, itemKey, etag(version));
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(externalLinksData(token, itemKey)).hasSize(1);

        // 模拟历史软删期间自动外链缺失
        int removed = jdbcTemplate.update("""
                DELETE FROM external_link
                 WHERE item_id = ? AND system = 'docmost' AND external_id = ?
                   AND metadata->>'source' = 'DESCRIPTION_AUTO'
                """, itemId, pageId);
        assertThat(removed).isEqualTo(1);
        assertThat(externalLinksData(token, itemKey)).isEmpty();

        ResponseEntity<String> restored = restoreItem(token, itemKey);
        assertThat(restored.getStatusCode()).as(restored.getBody())
                .isEqualTo(HttpStatus.OK);
        JsonNode restoredLink = waitForLink(token, itemKey, pageId, "RESOLVED", 8000);
        assertThat(restoredLink.path("title").asText()).isEqualTo("真实标题-" + pageId);
        assertThat(restoredLink.path("url").asText())
                .isEqualTo("https://docmost.example.com/p/restore-" + pageId);
        JsonNode event = lastEventForField(token, itemKey, "external_link");
        assertThat(event).isNotNull();
        assertThat(eventJson(event, "newValue").path("added").get(0)
                .path("externalId").asText()).isEqualTo(pageId);
        assertThat(parseActorId(event)).isEqualTo(adminId());
    }

    // ------------------------------------------------------------------
    // 4. 存量回填：只处理未删除项、保留手工链接、重复执行幂等
    // ------------------------------------------------------------------

    @Test
    void backfillIsIdempotentAndSkipsDeletedItems() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        stubTitleSuccess();

        String id1 = newPageId("g");
        String id2 = newPageId("h");
        String fakeId = newPageId("i");
        String id3 = newPageId("j");

        String itemKey1 = createItem(token, key,
                payload("TASK", "存量一", "旧描述")).path("itemKey").asText();
        String itemKey2 = createItem(token, key,
                payload("TASK", "存量二", "旧描述")).path("itemKey").asText();
        String itemKey3 = createItem(token, key,
                payload("TASK", "存量已删", "旧描述")).path("itemKey").asText();
        long itemId1 = itemId(itemKey1);
        long itemId2 = itemId(itemKey2);
        long itemId3 = itemId(itemKey3);

        insertExternalLink(itemId1, "docmost", "document", "manual-backfill-1",
                "https://docmost.example.com/p/manual-backfill-1", "手工保留",
                "{\"source\":\"MANUAL\"}");

        String legacyDesc1 = "[存量文档一](https://docmost.example.com/p/legacy-" + id1 + ")";
        String legacyDesc2 = "https://docmost.example.com/p/legacy-" + id2 + "\n"
                + "```\nhttps://docmost.example.com/p/fenced-" + fakeId + "\n```";
        String deletedDesc = "[已删文档](https://docmost.example.com/p/deleted-" + id3 + ")";
        jdbcTemplate.update("UPDATE work_item SET description = ? WHERE id = ?",
                legacyDesc1, itemId1);
        jdbcTemplate.update("UPDATE work_item SET description = ? WHERE id = ?",
                legacyDesc2, itemId2);
        ResponseEntity<String> deleted = deleteItem(token, itemKey3, null);
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        jdbcTemplate.update("UPDATE work_item SET description = ? WHERE id = ?",
                deletedDesc, itemId3);

        ExternalLinkSyncService.BackfillSummary first = syncService.backfillAll();
        assertThat(first.failedItems()).isZero();
        assertThat(first.changedLinks()).isGreaterThanOrEqualTo(2);

        JsonNode link1 = waitForLink(token, itemKey1, id1, "RESOLVED", 8000);
        assertThat(link1.path("title").asText()).isEqualTo("真实标题-" + id1);
        JsonNode link2 = waitForLink(token, itemKey2, id2, "RESOLVED", 8000);
        assertThat(link2.path("title").asText()).isEqualTo("真实标题-" + id2);

        JsonNode links1 = externalLinksData(token, itemKey1);
        assertThat(links1).hasSize(2);
        Map<String, JsonNode> map1 = indexByExternalId(links1);
        assertThat(map1.get("manual-backfill-1").path("title").asText())
                .isEqualTo("手工保留");
        assertThat(map1.get("manual-backfill-1").path("source").asText())
                .isEqualTo("MANUAL");
        assertThat(map1).doesNotContainKey(fakeId);
        assertThat(externalLinksData(token, itemKey2)).hasSize(1);
        assertThat(countLinksByItem(itemId3)).isZero();

        long events1 = countExternalLinkEvents(itemId1);
        long events2 = countExternalLinkEvents(itemId2);
        long rowsBefore = countExternalLinks(itemId1) + countExternalLinks(itemId2);

        ExternalLinkSyncService.BackfillSummary second = syncService.backfillAll();
        assertThat(second.failedItems()).isZero();
        assertThat(second.changedLinks()).isZero();
        assertThat(countExternalLinkEvents(itemId1)).isEqualTo(events1);
        assertThat(countExternalLinkEvents(itemId2)).isEqualTo(events2);
        assertThat(countExternalLinks(itemId1) + countExternalLinks(itemId2))
                .isEqualTo(rowsBefore);
        assertThat(externalLinksData(token, itemKey1)).hasSize(2);
        assertThat(externalLinksData(token, itemKey2)).hasSize(1);
    }

    // ------------------------------------------------------------------
    // 5. 外链接口权限、404/4002 语义、空态与不泄露内部错误
    // ------------------------------------------------------------------

    @Test
    void externalLinksApiEnforcesPermissionsAndDeletedSemantics() {
        String adminToken = adminToken();
        String key = nextKey();
        String ownerName = uniqueUsername();
        String viewerName = uniqueUsername();
        String memberName = uniqueUsername();
        String outsiderName = uniqueUsername();
        long ownerId = createUser(ownerName);
        long viewerId = createUser(viewerName);
        long memberId = createUser(memberName);
        createUser(outsiderName);
        createProject(key, ownerId, adminToken);
        invite(adminToken, key, viewerId, "VIEWER");
        invite(adminToken, key, memberId, "MEMBER");
        String ownerToken = loginAccessToken(ownerName, PASSWORD);
        String viewerToken = loginAccessToken(viewerName, PASSWORD);
        String memberToken = loginAccessToken(memberName, PASSWORD);
        String outsiderToken = loginAccessToken(outsiderName, PASSWORD);

        stubTitleSuccess();
        String pageId = newPageId("p");
        JsonNode created = createItem(ownerToken, key,
                payload("REQUIREMENT", "权限外链",
                        "[权限文档](https://docmost.example.com/p/perm-" + pageId + ")"));
        String itemKey = created.path("itemKey").asText();
        waitForLink(ownerToken, itemKey, pageId, "RESOLVED", 8000);

        ResponseEntity<String> ownerResponse = externalLinksResponse(ownerToken, itemKey);
        assertThat(ownerResponse.getStatusCode()).as(ownerResponse.getBody())
                .isEqualTo(HttpStatus.OK);
        JsonNode link = body(ownerResponse).path("data").get(0);
        assertLink(link, pageId, "https://docmost.example.com/p/perm-" + pageId,
                "真实标题-" + pageId, "RESOLVED");

        assertThat(externalLinksResponse(viewerToken, itemKey).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(externalLinksResponse(memberToken, itemKey).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        ResponseEntity<String> outsider = externalLinksResponse(outsiderToken, itemKey);
        assertThat(outsider.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(outsider).path("code").asInt()).isEqualTo(3010);

        ResponseEntity<String> badKey = externalLinksResponse(ownerToken, "not-a-key");
        assertThat(badKey.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(badKey).path("code").asInt()).isEqualTo(4001);

        ResponseEntity<String> missing = externalLinksResponse(ownerToken, key + "-99999");
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(missing).path("code").asInt()).isEqualTo(4001);

        String emptyItemKey = createItem(ownerToken, key,
                Map.of("type", "TASK", "title", "无描述")).path("itemKey").asText();
        ResponseEntity<String> empty = externalLinksResponse(ownerToken, emptyItemKey);
        assertThat(empty.getStatusCode()).as(empty.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(empty).path("data")).isEmpty();

        ResponseEntity<String> deleted = deleteItem(ownerToken, itemKey, null);
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        ResponseEntity<String> ownerDeleted = externalLinksResponse(ownerToken, itemKey);
        assertThat(ownerDeleted.getStatusCode()).as(ownerDeleted.getBody())
                .isEqualTo(HttpStatus.OK);
        assertThat(body(ownerDeleted).path("data")).hasSize(1);

        for (String token : List.of(viewerToken, memberToken)) {
            ResponseEntity<String> gone = externalLinksResponse(token, itemKey);
            assertThat(gone.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(body(gone).path("code").asInt()).isEqualTo(4002);
        }
        ResponseEntity<String> outsiderDeleted = externalLinksResponse(outsiderToken, itemKey);
        assertThat(outsiderDeleted.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(outsiderDeleted).path("code").asInt()).isEqualTo(3010);
    }

    // ------------------------------------------------------------------
    // 6. Docmost 超时不阻塞保存，失败写 FAILED 并按退避重试
    // ------------------------------------------------------------------

    @Test
    void docmostTimeoutDoesNotBlockSaveAndRetryWithBackoffSucceeds() throws Exception {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);

        String slowId = newPageId("s");
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch fetchStarted = new CountDownLatch(1);
        CountDownLatch allowReturn = new CountDownLatch(1);
        when(docmostClient.fetchTitle(eq(slowId), anyBoolean())).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                fetchStarted.countDown();
                try {
                    allowReturn.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                return DocmostClient.FetchResult.failure(
                        DocmostClient.FailureKind.TIMEOUT, -1);
            }
            return DocmostClient.FetchResult.success("重试成功标题");
        });

        ResponseEntity<String> createdResponse;
        long elapsedMs;
        try {
            long started = System.nanoTime();
            createdResponse = postItem(token, key, payload("TASK",
                    "超时文档", "[超时文档](https://docmost.example.com/p/slow-" + slowId + ")"));
            elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertThat(createdResponse.getStatusCode()).as(createdResponse.getBody())
                    .isEqualTo(HttpStatus.OK);
            assertThat(elapsedMs).as("Docmost timeout must not block save")
                    .isLessThan(2000L);
            assertThat(fetchStarted.await(5, TimeUnit.SECONDS))
                    .as("async title resolution should start after commit").isTrue();
        } finally {
            allowReturn.countDown();
        }
        String itemKey = body(createdResponse).path("data").path("itemKey").asText();
        long itemId = itemId(itemKey);

        JsonNode failed = waitForLink(token, itemKey, slowId, "FAILED", 12000);
        assertThat(failed.path("title").asText()).isEqualTo("超时文档");
        assertThat(failed.path("url").asText())
                .isEqualTo("https://docmost.example.com/p/slow-" + slowId);
        long linkId = Long.parseLong(failed.path("id").asText());

        String metadataAfterFailure = linkMetadata(linkId);
        JsonNode meta = objectMapper.readTree(metadataAfterFailure);
        assertThat(meta.path("attempts").asInt()).isEqualTo(1);
        assertThat(meta.path("lastFailure").asText()).isEqualTo("TIMEOUT");
        assertThat(meta.path("nextRetryAt").isTextual()).isTrue();
        OffsetDateTime nextRetry = OffsetDateTime.parse(meta.path("nextRetryAt").asText());
        assertThat(nextRetry).isAfter(OffsetDateTime.now().plusSeconds(20));

        // 模拟退避窗口已到期，触发与定时任务相同的重试入口
        jdbcTemplate.update("""
                UPDATE external_link
                   SET metadata = metadata || CAST(? AS jsonb)
                 WHERE id = ?
                """, "{\"nextRetryAt\":\"2000-01-01T00:00:00Z\"}", linkId);
        assertThat(titleResolver.retryDue()).isGreaterThanOrEqualTo(1);

        JsonNode resolved = waitForLink(token, itemKey, slowId, "RESOLVED", 8000);
        assertThat(resolved.path("title").asText()).isEqualTo("重试成功标题");
        JsonNode metaAfterRetry = objectMapper.readTree(linkMetadata(linkId));
        assertThat(metaAfterRetry.path("attempts").asInt()).isZero();
        assertThat(metaAfterRetry.path("lastFailure").isNull()).isTrue();
        assertThat(metaAfterRetry.path("nextRetryAt").isNull()).isTrue();
        assertThat(metaAfterRetry.path("resolvedAt").isTextual()).isTrue();
        assertThat(calls.get()).isGreaterThanOrEqualTo(2);
    }

    // ------------------------------------------------------------------
    // 7. Docmost 不可用时使用回退标题并标记 FAILED
    // ------------------------------------------------------------------

    @Test
    void failedResolutionKeepsFallbackTitlesForAnchorUrlAndBareLinks() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        when(docmostClient.fetchTitle(anyString(), anyBoolean()))
                .thenReturn(DocmostClient.FetchResult.failure(
                        DocmostClient.FailureKind.HTTP_ERROR, 500));

        String anchorId = newPageId("k");
        String urlAnchorId = newPageId("m");
        String bareId = newPageId("n");
        String urlAnchor = "https://docmost.example.com/p/urlanchor-" + urlAnchorId;
        String bareUrl = "https://docmost.example.com/p/bare-" + bareId;
        String description = "[锚文本标题](https://docmost.example.com/p/anchor-" + anchorId + ")\n"
                + "[" + urlAnchor + "](" + urlAnchor + ")\n"
                + bareUrl + "。";
        JsonNode created = createItem(token, key,
                payload("REQUIREMENT", "失败回退", description));
        String itemKey = created.path("itemKey").asText();

        JsonNode links = waitForAllLinks(token, itemKey, 3, "FAILED", 8000);
        Map<String, JsonNode> byExt = indexByExternalId(links);
        assertLink(byExt.get(anchorId), anchorId,
                "https://docmost.example.com/p/anchor-" + anchorId,
                "锚文本标题", "FAILED");
        assertLink(byExt.get(urlAnchorId), urlAnchorId, urlAnchor,
                "urlanchor-" + urlAnchorId, "FAILED");
        assertLink(byExt.get(bareId), bareId, bareUrl,
                "bare-" + bareId, "FAILED");
        assertThat(links).allSatisfy(link -> {
            assertThat(link.path("system").asText()).isEqualTo("docmost");
            assertThat(link.path("linkType").asText()).isEqualTo("document");
            assertThat(link.path("source").asText()).isEqualTo("DESCRIPTION_AUTO");
            assertThat(link.path("title").asText()).isNotBlank();
        });
    }

    // ------------------------------------------------------------------
    // 8. 并发重复保存：唯一索引去重、事件不重复、最终幂等
    // ------------------------------------------------------------------

    @Test
    void concurrentSavesAreIdempotentAndRecordEachAddedLinkOnce() throws Exception {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        stubTitleSuccess();

        JsonNode created = createItem(token, key,
                Map.of("type", "TASK", "title", "并发同步"));
        String itemKey = created.path("itemKey").asText();
        long itemId = itemId(itemKey);
        long actorId = adminId();
        String id1 = newPageId("q");
        String id2 = newPageId("u");
        String description = "[并发一](https://docmost.example.com/p/race-" + id1 + ")\n"
                + "[并发二](https://docmost.example.com/p/race-" + id2 + ")";

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    txTemplate.executeWithoutResult(status ->
                            syncService.syncFromDescription(itemId, description, actorId));
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(countAutoLinksByItem(itemId)).isEqualTo(2);
        Long distinct = jdbcTemplate.queryForObject("""
                SELECT count(DISTINCT external_id)
                  FROM external_link
                 WHERE item_id = ? AND system = 'docmost'
                   AND metadata->>'source' = 'DESCRIPTION_AUTO'
                """, Long.class, itemId);
        assertThat(distinct).isEqualTo(2L);

        waitForLink(token, itemKey, id1, "RESOLVED", 8000);
        waitForLink(token, itemKey, id2, "RESOLVED", 8000);

        List<String> addedIds = new ArrayList<>();
        List<String> removedIds = new ArrayList<>();
        for (JsonNode event : eventsData(token, itemKey, 1, 100).path("list")) {
            if (!"external_link".equals(event.path("field").asText())) {
                continue;
            }
            JsonNode added = eventJson(event, "newValue").path("added");
            added.forEach(node -> addedIds.add(node.path("externalId").asText()));
            JsonNode removed = eventJson(event, "oldValue").path("removed");
            removed.forEach(node -> removedIds.add(node.path("externalId").asText()));
        }
        assertThat(addedIds).containsExactlyInAnyOrder(id1, id2);
        assertThat(removedIds).isEmpty();
    }

    // ------------------------------------------------------------------
    // 私有辅助
    // ------------------------------------------------------------------

    private String adminToken() {
        if (cachedAdminToken == null) {
            cachedAdminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        }
        return cachedAdminToken;
    }

    private long adminId() {
        if (cachedAdminId == null) {
            cachedAdminId = jdbcTemplate.queryForObject(
                    "SELECT id FROM app_user WHERE username = ?", Long.class, ADMIN_USERNAME);
            assertThat(cachedAdminId).isNotNull();
        }
        return cachedAdminId;
    }

    private static String nextKey() {
        int n = SEQ.incrementAndGet();
        return "E" + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    private static char letter(int index) {
        return (char) ('A' + index);
    }

    private static String uniqueUsername() {
        return "e" + nextKey().toLowerCase(Locale.ROOT);
    }

    private long createUser(String username) {
        ResponseEntity<String> response = exchange("/api/v1/users", HttpMethod.POST,
                jsonEntity(Map.of(
                        "username", username,
                        "displayName", username,
                        "password", PASSWORD,
                        "systemAdmin", false), adminToken()));
        assertThat(response.getStatusCode())
                .as("create user %s: %s", username, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response).path("data").path("id").asLong();
    }

    private JsonNode createProject(String key, Long ownerId, String token) {
        Map<String, Object> request = new HashMap<>();
        request.put("key", key);
        request.put("name", "项目 " + key);
        if (ownerId != null) {
            request.put("ownerId", ownerId);
        }
        ResponseEntity<String> response = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(request, token));
        assertThat(response.getStatusCode())
                .as("create project %s: %s", key, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private void invite(String token, String key, long userId, String role) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/members",
                HttpMethod.POST, jsonEntity(Map.of("userId", userId, "role", role), token));
        assertThat(response.getStatusCode())
                .as("invite %s: %s", userId, response.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    private static Map<String, Object> payload(String type, String title, String description) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", type);
        payload.put("title", title);
        payload.put("description", description);
        if ("BUG".equals(type)) {
            payload.put("severity", "major");
        }
        return payload;
    }

    private HttpEntity<String> itemEntity(Map<String, Object> payload, String token,
            String ifMatch) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (ifMatch != null) {
            headers.set("If-Match", ifMatch);
        }
        try {
            return new HttpEntity<>(objectMapper.writeValueAsString(payload), headers);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private ResponseEntity<String> postItem(String token, String key,
            Map<String, Object> payload) {
        return exchange("/api/v1/projects/" + key + "/work-items", HttpMethod.POST,
                itemEntity(payload, token, null));
    }

    private JsonNode createItem(String token, String key, Map<String, Object> payload) {
        ResponseEntity<String> response = postItem(token, key, payload);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private ResponseEntity<String> patchItem(String token, String itemKey, String ifMatch,
            Map<String, Object> payload) {
        return exchange("/api/v1/work-items/" + itemKey, HttpMethod.PATCH,
                itemEntity(payload, token, ifMatch));
    }

    private ResponseEntity<String> deleteItem(String token, String itemKey, String ifMatch) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (ifMatch != null) {
            headers.set("If-Match", ifMatch);
        }
        return exchange("/api/v1/work-items/" + itemKey, HttpMethod.DELETE,
                new HttpEntity<>(headers));
    }

    private ResponseEntity<String> restoreItem(String token, String itemKey) {
        return exchange("/api/v1/work-items/" + itemKey + "/restore", HttpMethod.POST,
                emptyEntity(token));
    }

    private static String etag(long version) {
        return "\"" + version + "\"";
    }

    private long itemId(String itemKey) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM work_item WHERE item_key = ?", Long.class, itemKey);
        assertThat(id).as("work item %s", itemKey).isNotNull();
        return id;
    }

    private void stubTitleSuccess() {
        when(docmostClient.fetchTitle(anyString(), anyBoolean()))
                .thenAnswer(invocation -> DocmostClient.FetchResult.success(
                        "真实标题-" + invocation.getArgument(0, String.class)));
    }

    private static String newPageId(String prefix) {
        return prefix + String.format("%08d", PAGE_SEQ.incrementAndGet());
    }

    private void assertLink(JsonNode link, String externalId, String url, String title,
            String status) {
        assertThat(link).as("external link %s", externalId).isNotNull();
        assertThat(link.path("id").asText()).isNotBlank();
        assertThat(link.path("system").asText()).isEqualTo("docmost");
        assertThat(link.path("linkType").asText()).isEqualTo("document");
        assertThat(link.path("externalId").asText()).isEqualTo(externalId);
        assertThat(link.path("url").asText()).isEqualTo(url);
        assertThat(link.path("title").asText()).isEqualTo(title);
        assertThat(link.path("source").asText()).isEqualTo("DESCRIPTION_AUTO");
        assertThat(link.path("resolveStatus").asText()).isEqualTo(status);
    }

    private JsonNode waitForLink(String token, String itemKey, String externalId,
            String expectedStatus, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            for (JsonNode link : externalLinksData(token, itemKey)) {
                if (externalId.equals(link.path("externalId").asText())) {
                    last = link;
                    if (expectedStatus.equals(link.path("resolveStatus").asText())) {
                        return link;
                    }
                }
            }
            sleepQuietly(100);
        }
        throw new AssertionError("外链 " + externalId + " 未在 " + timeoutMs
                + "ms 内变为 " + expectedStatus + "，最后状态=" + last);
    }

    private JsonNode waitForAllLinks(String token, String itemKey, int expectedCount,
            String expectedStatus, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            last = externalLinksData(token, itemKey);
            if (last.size() == expectedCount) {
                boolean allMatched = true;
                for (JsonNode link : last) {
                    if (!expectedStatus.equals(link.path("resolveStatus").asText())) {
                        allMatched = false;
                        break;
                    }
                }
                if (allMatched) {
                    return last;
                }
            }
            sleepQuietly(100);
        }
        throw new AssertionError("工作项 " + itemKey + " 的 " + expectedCount + " 条外链未在 "
                + timeoutMs + "ms 内全部变为 " + expectedStatus + "，最后=" + last);
    }

    private ResponseEntity<String> externalLinksResponse(String token, String itemKey) {
        return exchange("/api/v1/work-items/" + itemKey + "/external-links",
                HttpMethod.GET, emptyEntity(token));
    }

    private JsonNode externalLinksData(String token, String itemKey) {
        ResponseEntity<String> response = externalLinksResponse(token, itemKey);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private Map<String, JsonNode> indexByExternalId(JsonNode links) {
        Map<String, JsonNode> byExternalId = new HashMap<>();
        for (JsonNode link : links) {
            String externalId = link.path("externalId").asText();
            JsonNode previous = byExternalId.put(externalId, link);
            assertThat(previous).as("duplicate externalId %s", externalId).isNull();
        }
        return byExternalId;
    }

    private JsonNode eventsData(String token, String itemKey, int page, int size) {
        ResponseEntity<String> response = exchange(
                "/api/v1/work-items/" + itemKey + "/events?page=" + page + "&size=" + size,
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private JsonNode lastEventForField(String token, String itemKey, String field) {
        for (JsonNode event : eventsData(token, itemKey, 1, 100).path("list")) {
            if (field.equals(event.path("field").asText())) {
                return event;
            }
        }
        return null;
    }

    private JsonNode eventJson(JsonNode event, String field) {
        if (event == null || event.isNull()) {
            return objectMapper.createObjectNode();
        }
        JsonNode value = event.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return objectMapper.createObjectNode();
        }
        String raw = value.asText();
        if (raw == null || raw.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(raw);
        } catch (Exception ex) {
            throw new AssertionError("事件字段 " + field + " 不是合法 JSON: " + raw, ex);
        }
    }

    private long parseActorId(JsonNode event) {
        return event.path("actorId").asLong();
    }

    private void insertExternalLink(long itemId, String system, String linkType,
            String externalId, String url, String title, String metadataJson) {
        jdbcTemplate.update("""
                INSERT INTO external_link
                    (item_id, system, link_type, external_id, url, title, metadata)
                VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                """, itemId, system, linkType, externalId, url, title, metadataJson);
    }

    private String linkMetadata(long linkId) {
        return jdbcTemplate.queryForObject(
                "SELECT metadata::text FROM external_link WHERE id = ?", String.class, linkId);
    }

    private long countExternalLinkEvents(long itemId) {
        Long count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM work_item_event
                 WHERE item_id = ? AND field = 'external_link'
                """, Long.class, itemId);
        return count == null ? 0L : count;
    }

    private long countExternalLinks(long itemId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM external_link WHERE item_id = ?", Long.class, itemId);
        return count == null ? 0L : count;
    }

    private long countLinksByItem(long itemId) {
        return countExternalLinks(itemId);
    }

    private long countAutoLinksByItem(long itemId) {
        Long count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM external_link
                 WHERE item_id = ? AND system = 'docmost'
                   AND metadata->>'source' = 'DESCRIPTION_AUTO'
                """, Long.class, itemId);
        return count == null ? 0L : count;
    }

    private long countAutoLinksForExternalId(long itemId, String externalId) {
        Long count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM external_link
                 WHERE item_id = ? AND system = 'docmost' AND external_id = ?
                   AND metadata->>'source' = 'DESCRIPTION_AUTO'
                """, Long.class, itemId, externalId);
        return count == null ? 0L : count;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting", ex);
        }
    }
}
