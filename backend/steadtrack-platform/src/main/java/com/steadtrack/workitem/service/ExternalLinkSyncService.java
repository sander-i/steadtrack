// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.steadtrack.workitem.domain.ExternalLink;
import com.steadtrack.workitem.repository.ExternalLinkMapper;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 描述与 {@code external_link} 的增量同步（STEADTRACK-33）。
 *
 * <p>仅维护 {@code system=docmost}、{@code link_type=document} 且
 * {@code metadata.source=DESCRIPTION_AUTO} 的外链：</p>
 * <ul>
 *   <li>新增描述中出现且不存在的文档链接，写入回退标题与 {@code resolveStatus=PENDING}；</li>
 *   <li>删除自动来源中已从描述移除的链接；</li>
 *   <li>不动手工来源、非 docmost 系统或其它 {@code external_id} 的记录；</li>
 *   <li>同一事务内生成差异并写 {@code external_link} 事件，事务提交后异步解析标题；</li>
 *   <li>重复执行幂等，可被创建 / PATCH / 恢复 / 启动回填复用。</li>
 * </ul>
 *
 * <p>使用 {@code NESTED} 传播：在外层保存事务中建立保存点，同步失败只回滚同步部分，
 * 工作项保存仍可提交。</p>
 */
@Service
public class ExternalLinkSyncService {

    private static final Logger log = LoggerFactory.getLogger(ExternalLinkSyncService.class);

    public static final String SYSTEM_DOCMOST = "docmost";
    public static final String LINK_TYPE_DOCUMENT = "document";
    public static final String SOURCE_DESCRIPTION_AUTO = "DESCRIPTION_AUTO";
    public static final String EVENT_FIELD = "external_link";
    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_RESOLVED = "RESOLVED";
    public static final String STATUS_FAILED = "FAILED";

    private static final int BACKFILL_BATCH = 200;

    private final ExternalLinkMapper externalLinkMapper;
    private final WorkItemEventService eventService;
    private final DocmostLinkExtractor extractor;
    private final DocmostProperties properties;
    private final ObjectMapper objectMapper;
    private final ExternalLinkTitleResolver titleResolver;
    private final TransactionTemplate transactionTemplate;

    public ExternalLinkSyncService(ExternalLinkMapper externalLinkMapper,
            WorkItemEventService eventService,
            DocmostLinkExtractor extractor,
            DocmostProperties properties,
            ObjectMapper objectMapper,
            ExternalLinkTitleResolver titleResolver,
            PlatformTransactionManager transactionManager) {
        this.externalLinkMapper = externalLinkMapper;
        this.eventService = eventService;
        this.extractor = extractor;
        this.properties = properties == null ? new DocmostProperties() : properties;
        this.objectMapper = objectMapper;
        this.titleResolver = titleResolver;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 按工作项描述同步自动外链（嵌套事务 / 保存点）。
     *
     * @param itemId      工作项 ID
     * @param description 最新描述 Markdown
     * @param actorId     事件操作人（当前用户或系统账号）
     * @return 新建或 URL 变化需要解析标题的外链 ID 列表
     */
    @Transactional(propagation = Propagation.NESTED, rollbackFor = Exception.class)
    public List<Long> syncFromDescription(long itemId, String description, long actorId) {
        return syncFromDescription(itemId, description, actorId, true);
    }

    /**
     * 同上，可关闭事件写入（仅用于内部幂等修复场景）。
     */
    @Transactional(propagation = Propagation.NESTED, rollbackFor = Exception.class)
    public List<Long> syncFromDescription(long itemId, String description, long actorId,
            boolean recordEvents) {
        return syncCore(itemId, description, actorId, recordEvents).pendingIds();
    }

    /**
     * 启动时的存量幂等回填：扫描未删除且描述包含 Docmost 主机的全部工作项，
     * 逐项在独立事务中同步。单项失败不影响其它项，也不会阻止应用启动。
     *
     * @return 回填统计
     */
    public BackfillSummary backfillAll() {
        DocmostEndpoints endpoints = DocmostEndpoints.parse(properties.getBaseUrl());
        if (!endpoints.isValid()) {
            log.warn("docmost backfill skipped: invalid base URL configuration");
            return new BackfillSummary(0, 0, 0);
        }
        Long systemActor = externalLinkMapper.findSystemActorId();
        long actorId = systemActor == null ? 0L : systemActor;
        String host = endpoints.host();
        long afterId = 0L;
        int candidates = 0;
        int changedLinks = 0;
        int failedItems = 0;
        while (true) {
            List<ExternalLinkMapper.BackfillRow> rows =
                    externalLinkMapper.findBackfillCandidates(host, afterId, BACKFILL_BATCH);
            if (rows == null || rows.isEmpty()) {
                break;
            }
            for (ExternalLinkMapper.BackfillRow row : rows) {
                if (row == null || row.getId() == null) {
                    continue;
                }
                afterId = row.getId();
                candidates++;
                try {
                    SyncOutcome outcome = transactionTemplate.execute(status ->
                            syncCore(row.getId(), row.getDescription(), actorId, true));
                    if (outcome != null) {
                        changedLinks += outcome.added().size() + outcome.removed().size();
                    }
                } catch (RuntimeException ex) {
                    failedItems++;
                    log.warn("docmost backfill failed itemId={} error={}", row.getId(),
                            ex.getClass().getSimpleName());
                }
            }
            if (rows.size() < BACKFILL_BATCH) {
                break;
            }
        }
        if (candidates > 0) {
            log.info("docmost backfill finished candidates={} changedLinks={} failedItems={}",
                    candidates, changedLinks, failedItems);
        }
        return new BackfillSummary(candidates, changedLinks, failedItems);
    }

    /**
     * 同步核心逻辑；调用方负责事务边界（外层事务、保存点或 TransactionTemplate）。
     */
    private SyncOutcome syncCore(long itemId, String description, long actorId,
            boolean recordEvents) {
        List<DocmostLinkExtractor.ExtractedLink> extracted = extractor.extract(description);
        List<ExternalLink> existing = externalLinkMapper.findByItemId(itemId);

        Map<String, ExternalLink> autoByExternalId = new LinkedHashMap<>();
        Set<String> nonAutoExternalIds = new LinkedHashSet<>();
        for (ExternalLink link : existing) {
            if (isAutoDocmost(link)) {
                autoByExternalId.putIfAbsent(link.getExternalId(), link);
            } else if (link.getExternalId() != null) {
                nonAutoExternalIds.add(link.getExternalId());
            }
        }

        List<LinkChange> added = new ArrayList<>();
        List<LinkChange> removed = new ArrayList<>();
        List<Long> pendingIds = new ArrayList<>();
        Set<String> matchedExternalIds = new LinkedHashSet<>();

        for (DocmostLinkExtractor.ExtractedLink candidate : extracted) {
            String externalId = candidate.externalId();
            if (externalId == null || externalId.isBlank()) {
                continue;
            }
            matchedExternalIds.add(externalId);
            if (nonAutoExternalIds.contains(externalId)) {
                // 同 external_id 已有手工或其它来源记录：绝不覆盖或重复创建。
                continue;
            }
            ExternalLink link = autoByExternalId.get(externalId);
            if (link != null) {
                updateExistingAutoLink(link, candidate, pendingIds);
            } else {
                insertNewAutoLink(itemId, candidate, pendingIds, added);
            }
        }

        for (ExternalLink link : autoByExternalId.values()) {
            if (!matchedExternalIds.contains(link.getExternalId())) {
                if (externalLinkMapper.deleteAutoById(link.getId()) > 0) {
                    removed.add(new LinkChange(link.getExternalId(), link.getUrl()));
                }
            }
        }

        if (recordEvents && (!added.isEmpty() || !removed.isEmpty())) {
            String oldValue = removed.isEmpty() ? null : eventJson("removed", removed);
            String newValue = added.isEmpty() ? null : eventJson("added", added);
            eventService.append(itemId, EVENT_FIELD, oldValue, newValue, actorId);
        }

        if (!pendingIds.isEmpty()) {
            titleResolver.resolveAfterCommit(pendingIds);
        }
        return new SyncOutcome(added, removed, pendingIds);
    }

    private void insertNewAutoLink(long itemId,
            DocmostLinkExtractor.ExtractedLink candidate, List<Long> pendingIds,
            List<LinkChange> added) {
        OffsetDateTime now = OffsetDateTime.now();
        ObjectNode metadata = objectMapper.createObjectNode();
        metadata.put("source", SOURCE_DESCRIPTION_AUTO);
        putNullable(metadata, "anchorText", candidate.anchorText());
        putNullable(metadata, "pageId", candidate.pageId());
        metadata.put("resolveStatus", STATUS_PENDING);
        metadata.putNull("resolvedAt");
        metadata.put("firstSeenAt", now.toString());
        metadata.put("attempts", 0);
        metadata.putNull("lastAttemptAt");
        metadata.putNull("nextRetryAt");
        metadata.putNull("lastFailure");

        ExternalLink link = new ExternalLink();
        link.setItemId(itemId);
        link.setSystem(SYSTEM_DOCMOST);
        link.setLinkType(LINK_TYPE_DOCUMENT);
        link.setExternalId(candidate.externalId());
        link.setUrl(candidate.url());
        link.setTitle(candidate.fallbackTitle());
        link.setMetadata(metadata.toString());
        int inserted = externalLinkMapper.insertIfAbsent(link);
        if (inserted == 1) {
            Long id = link.getId();
            if (id == null) {
                ExternalLink stored = externalLinkMapper.findByItemAndExternalId(itemId,
                        SYSTEM_DOCMOST, candidate.externalId());
                id = stored == null ? null : stored.getId();
            }
            if (id != null) {
                pendingIds.add(id);
            }
            added.add(new LinkChange(candidate.externalId(), candidate.url()));
            return;
        }
        // 唯一键冲突：并发保存已插入同一文档。重读后不重复记事件，不重复解析。
        ExternalLink concurrent = externalLinkMapper.findByItemAndExternalId(itemId,
                SYSTEM_DOCMOST, candidate.externalId());
        if (concurrent != null && isAutoDocmost(concurrent)
                && !STATUS_RESOLVED.equals(metadataText(concurrent.getMetadata(),
                        "resolveStatus"))) {
            pendingIds.add(concurrent.getId());
        }
    }

    private void updateExistingAutoLink(ExternalLink existing,
            DocmostLinkExtractor.ExtractedLink candidate, List<Long> pendingIds) {
        ObjectNode metadata = parseMetadata(existing.getMetadata());
        String existingAnchor = text(metadata, "anchorText");
        String existingPageId = text(metadata, "pageId");
        boolean urlChanged = !Objects.equals(existing.getUrl(), candidate.url());
        boolean anchorChanged = !Objects.equals(existingAnchor, candidate.anchorText());
        boolean pageIdChanged = !Objects.equals(existingPageId, candidate.pageId());
        boolean resolved = STATUS_RESOLVED.equals(text(metadata, "resolveStatus"));
        boolean titleChanged = !resolved
                && !Objects.equals(existing.getTitle(), candidate.fallbackTitle());
        if (!urlChanged && !anchorChanged && !pageIdChanged && !titleChanged) {
            return;
        }
        ObjectNode patch = objectMapper.createObjectNode();
        putNullable(patch, "anchorText", candidate.anchorText());
        putNullable(patch, "pageId", candidate.pageId());
        if (urlChanged && !resolved) {
            // 未解析成功的 URL 变化：回到 PENDING 并重置退避，事务提交后重新解析。
            patch.put("resolveStatus", STATUS_PENDING);
            patch.put("attempts", 0);
            patch.putNull("nextRetryAt");
            patch.putNull("lastFailure");
            patch.putNull("resolvedAt");
        }
        externalLinkMapper.updateAutoLink(existing.getId(), candidate.url(),
                candidate.fallbackTitle(), patch.toString());
        if (urlChanged && !resolved) {
            pendingIds.add(existing.getId());
        }
    }

    private boolean isAutoDocmost(ExternalLink link) {
        if (link == null || !SYSTEM_DOCMOST.equals(link.getSystem())) {
            return false;
        }
        return SOURCE_DESCRIPTION_AUTO.equals(metadataText(link.getMetadata(), "source"));
    }

    private String eventJson(String key, List<LinkChange> changes) {
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode array = root.putArray(key);
        for (LinkChange change : changes) {
            ObjectNode item = array.addObject();
            item.put("externalId", change.externalId());
            item.put("url", change.url());
        }
        return root.toString();
    }

    private ObjectNode parseMetadata(String raw) {
        if (raw != null && !raw.isBlank()) {
            try {
                JsonNode node = objectMapper.readTree(raw);
                if (node != null && node.isObject()) {
                    return (ObjectNode) node;
                }
            } catch (Exception ignored) {
                // 非法 metadata 按空对象处理，不视为自动外链。
            }
        }
        return objectMapper.createObjectNode();
    }

    private String metadataText(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(raw);
            return text(node, field);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || !value.isTextual()) {
            return null;
        }
        String text = value.asText();
        return text == null || text.isBlank() ? null : text;
    }

    private static void putNullable(ObjectNode node, String field, String value) {
        if (value == null || value.isBlank()) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private record LinkChange(String externalId, String url) {
    }

    private record SyncOutcome(List<LinkChange> added, List<LinkChange> removed,
            List<Long> pendingIds) {
    }

    /**
     * 启动回填统计。
     */
    public record BackfillSummary(int candidates, int changedLinks, int failedItems) {
    }
}
