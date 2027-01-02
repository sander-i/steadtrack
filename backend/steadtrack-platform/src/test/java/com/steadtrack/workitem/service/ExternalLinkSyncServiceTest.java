package com.steadtrack.workitem.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.workitem.domain.ExternalLink;
import com.steadtrack.workitem.repository.ExternalLinkMapper;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 同步 diff 单元测试（STEADTRACK-33）：新增/删除/去重/不误删非自动外链/事件载荷/幂等。
 */
class ExternalLinkSyncServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private ExternalLinkMapper mapper;
    private WorkItemEventService eventService;
    private ExternalLinkTitleResolver titleResolver;
    private ExternalLinkSyncService service;

    @BeforeEach
    void setUp() {
        mapper = mock(ExternalLinkMapper.class);
        eventService = mock(WorkItemEventService.class);
        titleResolver = mock(ExternalLinkTitleResolver.class);
        DocmostProperties docmostProperties = new DocmostProperties();
        docmostProperties.setBaseUrl("https://docmost.example.com");
        DocmostLinkExtractor extractor = new DocmostLinkExtractor(docmostProperties);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        service = new ExternalLinkSyncService(mapper, eventService, extractor,
                docmostProperties, objectMapper, titleResolver, txManager);
    }

    @Test
    void createsAutoLinksWithFallbackTitlePendingMetadataAndEvent() {
        when(mapper.findByItemId(1L)).thenReturn(List.of());
        when(mapper.insertIfAbsent(any(ExternalLink.class))).thenAnswer(invocation -> {
            ExternalLink link = invocation.getArgument(0);
            link.setId("12345678".equals(link.getExternalId()) ? 101L : 102L);
            return 1;
        });
        String description = """
                [设计文档](https://docmost.example.com/s/space/p/design-12345678)
                重复 https://docmost.example.com/s/space/p/design-12345678
                裸链接 docmost.example.com/docs/space/guide-87654321
                `https://docmost.example.com/p/code-11112222`
                """;

        List<Long> pending = service.syncFromDescription(1L, description, 9L);

        assertThat(pending).containsExactlyInAnyOrder(101L, 102L);
        ArgumentCaptor<ExternalLink> linkCaptor = ArgumentCaptor.forClass(ExternalLink.class);
        verify(mapper, times(2)).insertIfAbsent(linkCaptor.capture());
        List<ExternalLink> inserted = linkCaptor.getAllValues();
        assertThat(inserted).allSatisfy(link -> {
            assertThat(link.getItemId()).isEqualTo(1L);
            assertThat(link.getSystem()).isEqualTo("docmost");
            assertThat(link.getLinkType()).isEqualTo("document");
        });
        ExternalLink design = inserted.stream()
                .filter(link -> "12345678".equals(link.getExternalId())).findFirst().orElseThrow();
        assertThat(design.getTitle()).isEqualTo("设计文档");
        assertThat(design.getUrl())
                .isEqualTo("https://docmost.example.com/s/space/p/design-12345678");
        JsonNode metadata = readJson(design.getMetadata());
        assertThat(metadata.path("source").asText()).isEqualTo("DESCRIPTION_AUTO");
        assertThat(metadata.path("resolveStatus").asText()).isEqualTo("PENDING");
        assertThat(metadata.path("anchorText").asText()).isEqualTo("设计文档");
        assertThat(metadata.has("firstSeenAt")).isTrue();

        ArgumentCaptor<String> oldValue = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> newValue = ArgumentCaptor.forClass(String.class);
        verify(eventService).append(eq(1L), eq("external_link"), oldValue.capture(),
                newValue.capture(), eq(9L));
        assertThat(oldValue.getValue()).isNull();
        JsonNode eventNew = readJson(newValue.getValue());
        assertThat(eventNew.path("added")).hasSize(2);
        assertThat(eventNew.path("added").get(0).path("externalId").asText()).isEqualTo("12345678");
        assertThat(eventNew.path("added").get(0).path("url").asText()).contains("docmost.example.com");
        verify(titleResolver).resolveAfterCommit(pending);
    }

    @Test
    void unchangedExistingAutoLinksAreNoopAndIdempotent() {
        ExternalLink existing = autoLink(10L, "12345678",
                "https://docmost.example.com/p/same-12345678", "锚文本", "RESOLVED");
        when(mapper.findByItemId(2L)).thenReturn(List.of(existing));

        List<Long> pending = service.syncFromDescription(2L,
                "[锚文本](https://docmost.example.com/p/same-12345678)", 9L);

        assertThat(pending).isEmpty();
        verify(mapper, never()).insertIfAbsent(any());
        verify(mapper, never()).updateAutoLink(anyLong(), anyString(), anyString(), anyString());
        verify(mapper, never()).deleteAutoById(anyLong());
        verify(eventService, never()).append(anyLong(), anyString(), any(), any(), anyLong());
        verify(titleResolver, never()).resolveAfterCommit(any());
    }

    @Test
    void removesAbsentAutoLinkButNeverTouchesManualOrOtherSystems() {
        ExternalLink autoRemoved = autoLink(11L, "11111111",
                "https://docmost.example.com/p/gone-11111111", "旧文档", "RESOLVED");
        ExternalLink manualDocmost = new ExternalLink();
        manualDocmost.setId(12L);
        manualDocmost.setItemId(3L);
        manualDocmost.setSystem("docmost");
        manualDocmost.setLinkType("document");
        manualDocmost.setExternalId("22222222");
        manualDocmost.setUrl("https://docmost.example.com/p/manual-22222222");
        manualDocmost.setTitle("手工标题");
        manualDocmost.setMetadata("{\"source\":\"MANUAL\"}");
        ExternalLink github = new ExternalLink();
        github.setId(13L);
        github.setItemId(3L);
        github.setSystem("github");
        github.setLinkType("pull_request");
        github.setExternalId("pr-1");
        github.setUrl("https://github.example.com/pr/1");
        github.setTitle("PR");
        github.setMetadata("{}");

        when(mapper.findByItemId(3L)).thenReturn(List.of(autoRemoved, manualDocmost, github));
        when(mapper.deleteAutoById(11L)).thenReturn(1);
        when(mapper.insertIfAbsent(any(ExternalLink.class))).thenAnswer(invocation -> {
            ExternalLink link = invocation.getArgument(0);
            link.setId(21L);
            return 1;
        });

        List<Long> pending = service.syncFromDescription(3L, """
                [手工同 ID](https://docmost.example.com/p/manual-22222222)
                新文档 https://docmost.example.com/p/fresh-33333333
                """, 9L);

        assertThat(pending).containsExactly(21L);
        verify(mapper).deleteAutoById(11L);
        verify(mapper, never()).deleteAutoById(12L);
        verify(mapper, never()).deleteAutoById(13L);
        verify(mapper, never()).updateAutoLink(eq(12L), anyString(), anyString(), anyString());
        ArgumentCaptor<ExternalLink> inserted = ArgumentCaptor.forClass(ExternalLink.class);
        verify(mapper, times(1)).insertIfAbsent(inserted.capture());
        assertThat(inserted.getValue().getExternalId()).isEqualTo("33333333");

        ArgumentCaptor<String> oldValue = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> newValue = ArgumentCaptor.forClass(String.class);
        verify(eventService).append(eq(3L), eq("external_link"), oldValue.capture(),
                newValue.capture(), eq(9L));
        JsonNode removed = readJson(oldValue.getValue()).path("removed");
        assertThat(removed).hasSize(1);
        assertThat(removed.get(0).path("externalId").asText()).isEqualTo("11111111");
        assertThat(removed.get(0).path("url").asText())
                .isEqualTo("https://docmost.example.com/p/gone-11111111");
        JsonNode added = readJson(newValue.getValue()).path("added");
        assertThat(added).hasSize(1);
        assertThat(added.get(0).path("externalId").asText()).isEqualTo("33333333");
    }

    @Test
    void urlChangeOnUnresolvedLinkResetsPendingAndSchedulesResolution() {
        ExternalLink existing = autoLink(31L, "44444444",
                "https://docmost.example.com/s/a/p/move-44444444", "旧锚", "FAILED");
        existing.setMetadata("""
                {"source":"DESCRIPTION_AUTO","anchorText":"旧锚","pageId":"44444444",
                 "resolveStatus":"FAILED","attempts":2,"nextRetryAt":"2026-01-01T00:00:00+08:00",
                 "lastFailure":"TIMEOUT"}
                """);
        when(mapper.findByItemId(4L)).thenReturn(List.of(existing));

        List<Long> pending = service.syncFromDescription(4L,
                "[新锚](https://docmost.example.com/s/b/p/move-44444444)", 9L);

        assertThat(pending).containsExactly(31L);
        ArgumentCaptor<String> patchCaptor = ArgumentCaptor.forClass(String.class);
        verify(mapper).updateAutoLink(eq(31L),
                eq("https://docmost.example.com/s/b/p/move-44444444"), eq("新锚"),
                patchCaptor.capture());
        JsonNode patch = readJson(patchCaptor.getValue());
        assertThat(patch.path("resolveStatus").asText()).isEqualTo("PENDING");
        assertThat(patch.path("attempts").asInt()).isZero();
        assertThat(patch.path("anchorText").asText()).isEqualTo("新锚");
        verify(titleResolver).resolveAfterCommit(List.of(31L));
    }

    @Test
    void urlChangeOnResolvedLinkKeepsResolvedTitleAndDoesNotSchedule() {
        ExternalLink existing = autoLink(41L, "55555555",
                "https://docmost.example.com/s/a/p/ready-55555555", "旧锚", "RESOLVED");
        existing.setTitle("真实文档标题");
        when(mapper.findByItemId(5L)).thenReturn(List.of(existing));

        List<Long> pending = service.syncFromDescription(5L,
                "[新锚](https://docmost.example.com/s/b/p/ready-55555555)", 9L);

        assertThat(pending).isEmpty();
        ArgumentCaptor<String> patchCaptor = ArgumentCaptor.forClass(String.class);
        verify(mapper).updateAutoLink(eq(41L),
                eq("https://docmost.example.com/s/b/p/ready-55555555"), eq("新锚"),
                patchCaptor.capture());
        JsonNode patch = readJson(patchCaptor.getValue());
        assertThat(patch.has("resolveStatus")).isFalse();
        verify(titleResolver, never()).resolveAfterCommit(any());
    }

    @Test
    void concurrentInsertConflictDoesNotDuplicateEvent() {
        when(mapper.findByItemId(6L)).thenReturn(List.of());
        when(mapper.insertIfAbsent(any(ExternalLink.class))).thenReturn(0);
        ExternalLink concurrent = autoLink(61L, "66666666",
                "https://docmost.example.com/p/race-66666666", null, "PENDING");
        when(mapper.findByItemAndExternalId(6L, "docmost", "66666666"))
                .thenReturn(concurrent);

        List<Long> pending = service.syncFromDescription(6L,
                "https://docmost.example.com/p/race-66666666", 9L);

        assertThat(pending).containsExactly(61L);
        verify(eventService, never()).append(anyLong(), anyString(), any(), any(), anyLong());
        verify(mapper, never()).updateAutoLink(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void clearingDescriptionRemovesAllAutoLinksAndWritesOnlyOldValue() {
        ExternalLink auto = autoLink(71L, "77777777",
                "https://docmost.example.com/p/clear-77777777", "文档", "RESOLVED");
        when(mapper.findByItemId(7L)).thenReturn(List.of(auto));
        when(mapper.deleteAutoById(71L)).thenReturn(1);

        List<Long> pending = service.syncFromDescription(7L, "已移除链接", 9L);

        assertThat(pending).isEmpty();
        ArgumentCaptor<String> oldValue = ArgumentCaptor.forClass(String.class);
        verify(eventService).append(eq(7L), eq("external_link"), oldValue.capture(),
                isNull(), eq(9L));
        assertThat(readJson(oldValue.getValue()).path("removed")).hasSize(1);
        verify(mapper).deleteAutoById(71L);
    }

    private ExternalLink autoLink(long id, String externalId, String url, String anchor,
            String status) {
        ExternalLink link = new ExternalLink();
        link.setId(id);
        link.setItemId(1L);
        link.setSystem("docmost");
        link.setLinkType("document");
        link.setExternalId(externalId);
        link.setUrl(url);
        link.setTitle(anchor == null ? "Docmost 文档" : anchor);
        link.setMetadata("{\"source\":\"DESCRIPTION_AUTO\",\"anchorText\":"
                + (anchor == null ? "null" : "\"" + anchor + "\"")
                + ",\"pageId\":\"" + externalId + "\",\"resolveStatus\":\"" + status + "\"}");
        return link;
    }

    private JsonNode readJson(String raw) {
        try {
            return objectMapper.readTree(raw);
        } catch (Exception ex) {
            throw new AssertionError("invalid JSON: " + raw, ex);
        }
    }
}
