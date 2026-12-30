package com.steadtrack.workitem.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.workitem.domain.ExternalLink;
import com.steadtrack.workitem.repository.ExternalLinkMapper;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 标题解析与重试单元测试（STEADTRACK-33）：成功回写、失败退避、已解析刷新失败保留旧标题、
 * 非自动外链忽略、提交后异步与缓存旁路。
 */
class ExternalLinkTitleResolverTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private ExternalLinkMapper mapper;
    private DocmostClient client;
    private DocmostProperties properties;
    private ExternalLinkTitleResolver resolver;

    @BeforeEach
    void setUp() {
        mapper = mock(ExternalLinkMapper.class);
        client = mock(DocmostClient.class);
        properties = new DocmostProperties();
        resolver = new ExternalLinkTitleResolver(mapper, client, properties, objectMapper);
    }

    @AfterEach
    void tearDown() {
        resolver.shutdown();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void successWritesRealTitleResolvedStatusAndClearsFailure() throws Exception {
        when(mapper.findById(5L)).thenReturn(link(5L,
                "{\"source\":\"DESCRIPTION_AUTO\",\"resolveStatus\":\"PENDING\",\"attempts\":2,"
                        + "\"pageId\":\"page-1\",\"anchorText\":\"回退标题\"}",
                "回退标题"));
        when(client.fetchTitle("page-1", false))
                .thenReturn(DocmostClient.FetchResult.success("真实需求文档"));

        boolean resolved = resolver.resolveLink(5L, false);

        assertThat(resolved).isTrue();
        ArgumentCaptor<String> patchCaptor = ArgumentCaptor.forClass(String.class);
        verify(mapper).updateResolution(eq(5L), eq("真实需求文档"), patchCaptor.capture());
        JsonNode patch = objectMapper.readTree(patchCaptor.getValue());
        assertThat(patch.path("resolveStatus").asText()).isEqualTo("RESOLVED");
        assertThat(patch.path("attempts").asInt()).isZero();
        assertThat(patch.path("nextRetryAt").isNull()).isTrue();
        assertThat(patch.path("lastFailure").isNull()).isTrue();
        assertThat(OffsetDateTime.parse(patch.path("resolvedAt").asText())).isNotNull();
        assertThat(patch.path("lastAttemptAt").asText()).isNotBlank();
    }

    @Test
    void missingTokenFailureSetsFailedAndBacksOffOneMinute() throws Exception {
        when(mapper.findById(6L)).thenReturn(link(6L,
                "{\"source\":\"DESCRIPTION_AUTO\",\"resolveStatus\":\"PENDING\",\"pageId\":\"page-2\"}",
                "Docmost 文档"));
        when(client.fetchTitle("page-2", false))
                .thenReturn(DocmostClient.FetchResult.failure(
                        DocmostClient.FailureKind.TOKEN_MISSING, -1));
        OffsetDateTime before = OffsetDateTime.now();

        boolean resolved = resolver.resolveLink(6L, false);

        assertThat(resolved).isFalse();
        ArgumentCaptor<String> patchCaptor = ArgumentCaptor.forClass(String.class);
        verify(mapper).updateMetadataOnly(eq(6L), patchCaptor.capture());
        verify(mapper, never()).updateResolution(any(Long.class), anyString(), anyString());
        JsonNode patch = objectMapper.readTree(patchCaptor.getValue());
        assertThat(patch.path("resolveStatus").asText()).isEqualTo("FAILED");
        assertThat(patch.path("attempts").asInt()).isEqualTo(1);
        assertThat(patch.path("lastFailure").asText()).isEqualTo("TOKEN_MISSING");
        OffsetDateTime nextRetry = OffsetDateTime.parse(patch.path("nextRetryAt").asText());
        assertThat(nextRetry).isAfterOrEqualTo(before.plusMinutes(1).minusSeconds(2));
        assertThat(nextRetry).isBeforeOrEqualTo(OffsetDateTime.now().plusMinutes(1).plusSeconds(2));
    }

    @Test
    void failureBackoffProgressesOneFiveThirtyMinutesThenDaily() throws Exception {
        assertThat(ExternalLinkTitleResolver.retryBackoff(1)).hasMinutes(1);
        assertThat(ExternalLinkTitleResolver.retryBackoff(2)).hasMinutes(5);
        assertThat(ExternalLinkTitleResolver.retryBackoff(3)).hasMinutes(30);
        assertThat(ExternalLinkTitleResolver.retryBackoff(4)).hasHours(24);
        assertThat(ExternalLinkTitleResolver.retryBackoff(9)).hasHours(24);

        when(mapper.findById(7L)).thenReturn(link(7L,
                "{\"source\":\"DESCRIPTION_AUTO\",\"resolveStatus\":\"FAILED\",\"attempts\":2,"
                        + "\"pageId\":\"page-3\"}", "Docmost 文档"));
        when(client.fetchTitle("page-3", false))
                .thenReturn(DocmostClient.FetchResult.failure(
                        DocmostClient.FailureKind.TIMEOUT, -1));
        OffsetDateTime before = OffsetDateTime.now();

        resolver.resolveLink(7L, false);

        ArgumentCaptor<String> patchCaptor = ArgumentCaptor.forClass(String.class);
        verify(mapper).updateMetadataOnly(eq(7L), patchCaptor.capture());
        JsonNode patch = objectMapper.readTree(patchCaptor.getValue());
        assertThat(patch.path("attempts").asInt()).isEqualTo(3);
        OffsetDateTime nextRetry = OffsetDateTime.parse(patch.path("nextRetryAt").asText());
        assertThat(nextRetry).isAfterOrEqualTo(before.plusMinutes(30).minusSeconds(2));
        assertThat(nextRetry).isBeforeOrEqualTo(OffsetDateTime.now().plusMinutes(30).plusSeconds(2));
    }

    @Test
    void ignoresNonDocmostOrManualLinksWithoutCallingClient() {
        ExternalLink manual = link(8L, "{\"source\":\"MANUAL\",\"resolveStatus\":\"PENDING\"}",
                "手工");
        when(mapper.findById(8L)).thenReturn(manual);
        assertThat(resolver.resolveLink(8L, false)).isFalse();
        verify(client, never()).fetchTitle(anyString(), anyBoolean());

        ExternalLink github = link(9L, "{\"source\":\"DESCRIPTION_AUTO\"}", "PR");
        github.setSystem("github");
        when(mapper.findById(9L)).thenReturn(github);
        assertThat(resolver.resolveLink(9L, false)).isFalse();
        assertThat(resolver.resolveLink(999L, false)).isFalse();
        verify(client, never()).fetchTitle(anyString(), anyBoolean());
    }

    @Test
    void freshResolvedLinkIsSkippedUnlessForcedOrStale() {
        OffsetDateTime now = OffsetDateTime.now();
        ExternalLink fresh = link(10L,
                "{\"source\":\"DESCRIPTION_AUTO\",\"resolveStatus\":\"RESOLVED\","
                        + "\"resolvedAt\":\"" + now.minusMinutes(5) + "\",\"pageId\":\"page-4\"}",
                "真实标题");
        when(mapper.findById(10L)).thenReturn(fresh);

        assertThat(resolver.resolveLink(10L, false)).isFalse();
        verify(client, never()).fetchTitle(anyString(), anyBoolean());

        when(client.fetchTitle("page-4", true))
                .thenReturn(DocmostClient.FetchResult.success("刷新后的标题"));
        assertThat(resolver.resolveLink(10L, true)).isTrue();
        verify(mapper).updateResolution(eq(10L), eq("刷新后的标题"), anyString());
    }

    @Test
    void staleResolvedLinkRefreshesWithBypassAndKeepsTitleOnFailure() throws Exception {
        OffsetDateTime now = OffsetDateTime.now();
        ExternalLink stale = link(11L,
                "{\"source\":\"DESCRIPTION_AUTO\",\"resolveStatus\":\"RESOLVED\",\"attempts\":0,"
                        + "\"resolvedAt\":\"" + now.minusHours(25) + "\",\"pageId\":\"page-5\"}",
                "旧真实标题");
        when(mapper.findById(11L)).thenReturn(stale);
        when(client.fetchTitle("page-5", true))
                .thenReturn(DocmostClient.FetchResult.failure(
                        DocmostClient.FailureKind.HTTP_ERROR, 500));

        assertThat(resolver.resolveLink(11L, false)).isFalse();

        ArgumentCaptor<String> patchCaptor = ArgumentCaptor.forClass(String.class);
        verify(mapper).updateMetadataOnly(eq(11L), patchCaptor.capture());
        verify(mapper, never()).updateResolution(any(Long.class), anyString(), anyString());
        JsonNode patch = objectMapper.readTree(patchCaptor.getValue());
        assertThat(patch.path("resolveStatus").isMissingNode()).isTrue();
        assertThat(patch.path("lastRefreshFailureAt").asText()).isNotBlank();
        assertThat(patch.path("lastFailure").asText()).isEqualTo("HTTP_ERROR");
    }

    @Test
    void resolveAfterCommitRunsAsyncOnlyAfterCommit() {
        when(mapper.findById(12L)).thenReturn(link(12L,
                "{\"source\":\"DESCRIPTION_AUTO\",\"resolveStatus\":\"PENDING\",\"pageId\":\"page-6\"}",
                "Docmost 文档"));
        when(client.fetchTitle("page-6", false))
                .thenReturn(DocmostClient.FetchResult.success("提交后解析标题"));
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        resolver.resolveAfterCommit(List.of(12L));

        verify(client, never()).fetchTitle(anyString(), anyBoolean());
        List<TransactionSynchronization> synchronizations =
                TransactionSynchronizationManager.getSynchronizations();
        assertThat(synchronizations).hasSize(1);
        synchronizations.forEach(TransactionSynchronization::afterCommit);
        verify(mapper, timeout(2000)).updateResolution(eq(12L), eq("提交后解析标题"), anyString());
    }

    @Test
    void resolveAfterCommitWithoutTransactionEnqueuesImmediately() {
        when(mapper.findById(13L)).thenReturn(link(13L,
                "{\"source\":\"DESCRIPTION_AUTO\",\"resolveStatus\":\"PENDING\",\"pageId\":\"page-7\"}",
                "Docmost 文档"));
        when(client.fetchTitle("page-7", false))
                .thenReturn(DocmostClient.FetchResult.success("无事务异步标题"));

        resolver.resolveAfterCommit(List.of(13L));

        verify(mapper, timeout(2000)).updateResolution(eq(13L), eq("无事务异步标题"), anyString());
    }

    private ExternalLink link(long id, String metadata, String title) {
        ExternalLink link = new ExternalLink();
        link.setId(id);
        link.setItemId(1L);
        link.setSystem("docmost");
        link.setLinkType("document");
        link.setExternalId("page-" + id);
        link.setUrl("https://docmost.example.com/p/page-" + id);
        link.setTitle(title);
        link.setMetadata(metadata);
        return link;
    }
}
