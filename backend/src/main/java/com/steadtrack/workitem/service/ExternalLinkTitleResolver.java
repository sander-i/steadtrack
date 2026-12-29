// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.steadtrack.workitem.domain.ExternalLink;
import com.steadtrack.workitem.repository.ExternalLinkMapper;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Docmost 外链标题解析与重试（STEADTRACK-33）。
 *
 * <p>写入时外链先带回退标题与 {@code resolveStatus=PENDING}；事务提交后异步调用
 * {@link DocmostClient}，成功回写真实标题与 {@code RESOLVED}，失败写 {@code FAILED}
 * 并按 1m / 5m / 30m / 24h 退避，之后由每日任务按 24h TTL 刷新标题。</p>
 *
 * <p>解析失败只记录安全分类（不含 Token、响应体、异常堆栈），且不阻塞工作项保存或
 * 页面读取。</p>
 */
@Service
public class ExternalLinkTitleResolver {

    private static final Logger log = LoggerFactory.getLogger(ExternalLinkTitleResolver.class);

    private static final int RETRY_BATCH = 200;

    private final ExternalLinkMapper externalLinkMapper;
    private final DocmostClient docmostClient;
    private final DocmostProperties properties;
    private final ObjectMapper objectMapper;
    private final ThreadPoolExecutor executor;
    private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();

    public ExternalLinkTitleResolver(ExternalLinkMapper externalLinkMapper,
            DocmostClient docmostClient,
            DocmostProperties properties,
            ObjectMapper objectMapper) {
        this.externalLinkMapper = externalLinkMapper;
        this.docmostClient = docmostClient;
        this.properties = properties == null ? new DocmostProperties() : properties;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        AtomicInteger threadSeq = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable,
                    "docmost-title-" + threadSeq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.executor = new ThreadPoolExecutor(2, 2, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(500), factory,
                (runnable, pool) -> {
                    throw new RejectedExecutionException("docmost title queue full");
                });
    }

    /**
     * 在事务提交后异步解析给定外链；无活动事务时立即入队。事务回滚不会触发。
     */
    public void resolveAfterCommit(Collection<Long> linkIds) {
        if (linkIds == null || linkIds.isEmpty()) {
            return;
        }
        List<Long> ids = new ArrayList<>(new LinkedHashSet<>(linkIds));
        if (ids.isEmpty()) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            enqueue(ids);
                        }
                    });
        } else {
            enqueue(ids);
        }
    }

    /**
     * 同步解析（测试 / 运维修复使用），返回成功数量。
     */
    public int resolveNow(Collection<Long> linkIds) {
        if (linkIds == null || linkIds.isEmpty()) {
            return 0;
        }
        int success = 0;
        for (Long id : new LinkedHashSet<>(linkIds)) {
            if (id == null) {
                continue;
            }
            if (resolveLink(id, true)) {
                success++;
            }
        }
        return success;
    }

    /**
     * 重试到期的 PENDING / FAILED 自动外链（由定时任务调用）。
     *
     * @return 本次尝试处理的条数
     */
    public int retryDue() {
        List<ExternalLink> due = externalLinkMapper.findDueForRetry(RETRY_BATCH);
        int processed = 0;
        for (ExternalLink link : due) {
            try {
                resolveLink(link.getId(), true);
                processed++;
            } catch (RuntimeException ex) {
                log.warn("docmost retry skipped linkId={} error={}", link.getId(),
                        ex.getClass().getSimpleName());
            }
        }
        if (processed > 0) {
            log.info("docmost retry processed links={}", processed);
        }
        return processed;
    }

    /**
     * 刷新超过 24h TTL 的已解析标题（由每日任务调用）；失败保留旧真实标题，等待下次刷新。
     *
     * @return 本次尝试处理的条数
     */
    public int refreshStale() {
        long ttlSeconds = Math.max(1L, titleTtl().toSeconds());
        List<ExternalLink> stale = externalLinkMapper.findStaleResolved(RETRY_BATCH, ttlSeconds);
        int processed = 0;
        for (ExternalLink link : stale) {
            try {
                resolveLink(link.getId(), true);
                processed++;
            } catch (RuntimeException ex) {
                log.warn("docmost refresh skipped linkId={} error={}", link.getId(),
                        ex.getClass().getSimpleName());
            }
        }
        if (processed > 0) {
            log.info("docmost title refresh processed links={}", processed);
        }
        return processed;
    }

    /**
     * 解析单条外链标题。
     *
     * @param linkId 外链 ID
     * @param force  true 时忽略短时缓存并允许刷新已解析项；false 时仅处理未解析或已过 TTL 项
     * @return 是否成功解析出真实标题
     */
    public boolean resolveLink(long linkId, boolean force) {
        ExternalLink link = externalLinkMapper.findById(linkId);
        if (link == null || !"docmost".equals(link.getSystem())) {
            return false;
        }
        ObjectNode metadata = parseMetadata(link.getMetadata());
        if (!"DESCRIPTION_AUTO".equals(text(metadata, "source"))) {
            return false;
        }
        boolean wasResolved = "RESOLVED".equals(text(metadata, "resolveStatus"));
        OffsetDateTime now = OffsetDateTime.now();
        if (wasResolved) {
            OffsetDateTime resolvedAt = parseTime(text(metadata, "resolvedAt"));
            boolean stale = resolvedAt == null
                    || !resolvedAt.plus(titleTtl()).isAfter(now);
            if (!force && !stale) {
                return false;
            }
        }
        String pageId = text(metadata, "pageId");
        if (pageId == null || pageId.isBlank()) {
            pageId = link.getExternalId();
        }
        // 已解析项刷新时跳过短时缓存，确保 24h TTL 后拿到 Docmost 最新标题。
        boolean bypassCache = force || wasResolved;
        DocmostClient.FetchResult result = docmostClient.fetchTitle(pageId, bypassCache);
        if (result != null && result.success() && result.title() != null
                && !result.title().isBlank()) {
            String title = DocmostLinkExtractor.truncate(result.title(),
                    DocmostLinkExtractor.MAX_TITLE_LENGTH);
            ObjectNode patch = objectMapper.createObjectNode();
            patch.put("resolveStatus", "RESOLVED");
            patch.put("resolvedAt", now.toString());
            patch.put("lastAttemptAt", now.toString());
            patch.put("attempts", 0);
            patch.putNull("nextRetryAt");
            patch.putNull("lastFailure");
            externalLinkMapper.updateResolution(link.getId(), title, patch.toString());
            return true;
        }
        DocmostClient.FailureKind kind = result == null || result.failure() == null
                ? DocmostClient.FailureKind.UNAVAILABLE : result.failure();
        int status = result == null ? -1 : result.statusCode();
        ObjectNode patch = objectMapper.createObjectNode();
        patch.put("lastAttemptAt", now.toString());
        patch.put("lastFailure", kind.name());
        if (wasResolved) {
            // TTL 刷新失败：保留真实标题与 RESOLVED 状态，次日定时任务再试。
            patch.put("lastRefreshFailureAt", now.toString());
            externalLinkMapper.updateMetadataOnly(link.getId(), patch.toString());
        } else {
            int attempts = Math.max(0, metadata.path("attempts").asInt(0)) + 1;
            patch.put("resolveStatus", "FAILED");
            patch.put("attempts", attempts);
            patch.put("nextRetryAt", now.plus(retryBackoff(attempts)).toString());
            externalLinkMapper.updateMetadataOnly(link.getId(), patch.toString());
        }
        log.debug("docmost link resolution failed linkId={} kind={} status={}",
                link.getId(), kind, status);
        return false;
    }

    /**
     * 失败重试退避：第 1 次 1 分钟、第 2 次 5 分钟、第 3 次 30 分钟、之后 24 小时。
     */
    public static Duration retryBackoff(int attempt) {
        if (attempt <= 1) {
            return Duration.ofMinutes(1);
        }
        if (attempt == 2) {
            return Duration.ofMinutes(5);
        }
        if (attempt == 3) {
            return Duration.ofMinutes(30);
        }
        return Duration.ofHours(24);
    }

    private void enqueue(Collection<Long> linkIds) {
        for (Long id : linkIds) {
            if (id == null) {
                continue;
            }
            try {
                executor.execute(() -> {
                    if (!inFlight.add(id)) {
                        return;
                    }
                    try {
                        resolveLink(id, false);
                    } catch (RuntimeException ex) {
                        log.warn("docmost async resolution skipped linkId={} error={}", id,
                                ex.getClass().getSimpleName());
                    } finally {
                        inFlight.remove(id);
                    }
                });
            } catch (RejectedExecutionException ex) {
                log.warn("docmost async resolution queue full; retry job will pick up later");
                return;
            }
        }
    }

    private ObjectNode parseMetadata(String raw) {
        if (raw != null && !raw.isBlank()) {
            try {
                JsonNode node = objectMapper.readTree(raw);
                if (node != null && node.isObject()) {
                    return (ObjectNode) node;
                }
            } catch (Exception ignored) {
                // 非法 metadata 按空对象处理，后续字段按默认值。
            }
        }
        return objectMapper.createObjectNode();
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

    private static OffsetDateTime parseTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(raw);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private Duration titleTtl() {
        Duration ttl = properties.getTitleTtl();
        return ttl == null || ttl.isZero() || ttl.isNegative()
                ? Duration.ofHours(24) : ttl;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
