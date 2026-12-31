// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 从工作项描述 Markdown 中提取 Docmost 文档链接（STEADTRACK-33）。
 *
 * <p>规则：</p>
 * <ul>
 *   <li>仅识别主机精确等于配置基址 host 的 {@code http/https} 链接（基址由
 *       {@code steadtrack.docmost.base-url} 注入）；支持 Markdown 链接、自动链接、裸 URL 与省略协议写法；</li>
 *   <li>忽略围栏代码块与行内代码；拒绝其它协议、userinfo、非白名单 host；</li>
 *   <li>URL 必须包含文档路径；归一化到配置基址源，保留 query，去除 fragment 与尾部标点；</li>
 *   <li>单条 URL 最长 1000 字符；单工作项最多 50 条有效外链，超出截断并告警；</li>
 *   <li>按文档标识去重；标题回退优先级：Markdown 锚文本（非 URL）&gt; 路径末段 &gt; 「Docmost 文档」。</li>
 * </ul>
 */
@Component
public class DocmostLinkExtractor {

    private static final Logger log = LoggerFactory.getLogger(DocmostLinkExtractor.class);

    public static final int MAX_URL_LENGTH = 1000;
    public static final int MAX_LINKS = 50;
    public static final int MAX_TITLE_LENGTH = 256;
    public static final int MAX_EXTERNAL_ID_LENGTH = 128;
    public static final String DEFAULT_TITLE = "Docmost 文档";

    /** Markdown 内联链接（不含图片）：[文本](目标 "可选标题")，目标可用尖括号包裹或含一层配对括号。 */
    private static final Pattern MARKDOWN_LINK = Pattern.compile(
            "(?<!!)\\[([^\\]\\n]*)\\]\\(\\s*(?:<([^>\\n]+)>|((?:[^\\s()]|\\([^\\s()]*\\))+))"
                    + "(?:\\s+(?:\"[^\"\\n]*\"|'[^'\\n]*'|\\([^)\\n]*\\)))?\\s*\\)");

    /** 自动链接：<scheme:...>。 */
    private static final Pattern AUTOLINK = Pattern.compile(
            "<([a-zA-Z][a-zA-Z0-9+.-]{1,31}:[^<>\\s]+)>");

    private static final Pattern SCHEME_PREFIX = Pattern.compile(
            "^[A-Za-z][A-Za-z0-9+.-]*:");

    private static final Pattern ABSOLUTE_URL = Pattern.compile(
            "^([A-Za-z][A-Za-z0-9+.-]*)://([^/?#]*)([^?#]*)(?:\\?([^#]*))?(?:#.*)?$");

    private static final Pattern FENCE_LINE = Pattern.compile(
            "^ {0,3}(`{3,}|~{3,})(.*)$");

    private static final Pattern PAGE_ID_SUFFIX = Pattern.compile(".*-([A-Za-z0-9]{8,})$");

    private static final Pattern SCHEME_PREFIX_FOR_ANCHOR = Pattern.compile(
            "^(?:javascript|data|mailto|http|https):");

    private static final Pattern DOMAIN_LIKE = Pattern.compile(
            "^(?:www\\.)?[a-z0-9-]+(?:\\.[a-z0-9-]+)+(?:[/:?#].*)?$");

    private static final String TRAILING_PUNCTUATION =
            ".,;:!?)]}>\"'*`_，。；：！？）】》」』、";

    private final DocmostProperties properties;

    public DocmostLinkExtractor() {
        this(new DocmostProperties());
    }

    @Autowired
    public DocmostLinkExtractor(DocmostProperties properties) {
        this.properties = properties == null ? new DocmostProperties() : properties;
    }

    /**
     * 按当前配置的基址与数量上限提取描述中的 Docmost 文档链接。
     */
    public List<ExtractedLink> extract(String description) {
        return extract(description, properties.getBaseUrl(), properties.getMaxLinks());
    }

    /**
     * 指定基址与上限提取（便于测试与数据修复）。
     */
    public List<ExtractedLink> extract(String description, String baseUrl, int maxLinks) {
        if (description == null || description.isBlank()) {
            return List.of();
        }
        DocmostEndpoints endpoints = DocmostEndpoints.parse(baseUrl);
        if (!endpoints.isValid()) {
            return List.of();
        }
        int limit = maxLinks <= 0 ? MAX_LINKS : Math.min(MAX_LINKS, maxLinks);
        ExtractorRun run = new ExtractorRun(endpoints, limit);
        String masked = maskFencedCodeBlocks(description);

        // 1) Markdown 链接：先提取再遮罩，避免目标 URL 被裸链接再次识别。
        char[] mdChars = masked.toCharArray();
        Matcher markdown = MARKDOWN_LINK.matcher(masked);
        while (markdown.find()) {
            String destination = markdown.group(2) != null
                    ? markdown.group(2) : markdown.group(3);
            String anchor = cleanAnchor(markdown.group(1));
            run.add(destination, anchor, markdown.start());
            maskRange(mdChars, markdown.start(), markdown.end());
        }

        // 2) 自动链接。
        String withoutMarkdown = new String(mdChars);
        char[] autoChars = withoutMarkdown.toCharArray();
        Matcher autolink = AUTOLINK.matcher(withoutMarkdown);
        while (autolink.find()) {
            run.add(autolink.group(1), null, autolink.start());
            maskRange(autoChars, autolink.start(), autolink.end());
        }

        // 3) 裸 URL / 省略协议写法。
        String bareText = new String(autoChars);
        Pattern barePattern = Pattern.compile(
                "(?i)(?<![A-Za-z0-9@._:/+~%=&-])(?:(https?)://|//)?("
                        + Pattern.quote(endpoints.host())
                        + ")(?::(\\d{1,5}))?(/[^\\s<>\"'`，。；：！？）】》」』、]*)?",
                Pattern.CASE_INSENSITIVE);
        Matcher bare = barePattern.matcher(bareText);
        while (bare.find()) {
            String scheme = bare.group(1);
            String port = bare.group(3);
            String path = bare.group(4);
            if (path == null) {
                continue;
            }
            StringBuilder raw = new StringBuilder();
            if (scheme != null) {
                raw.append(scheme).append("://");
            }
            raw.append(bare.group(2));
            if (port != null) {
                raw.append(':').append(port);
            }
            raw.append(path);
            run.add(raw.toString(), null, bare.start());
        }
        return run.finish();
    }

    // ------------------------------------------------------------------
    // 代码块 / 行内代码遮罩
    // ------------------------------------------------------------------

    private static String maskFencedCodeBlocks(String text) {
        String[] lines = text.split("\n", -1);
        StringBuilder out = new StringBuilder(text.length());
        boolean inFence = false;
        char fenceChar = 0;
        int fenceLen = 0;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            Matcher fence = FENCE_LINE.matcher(line);
            boolean matchesFence = fence.matches();
            if (inFence) {
                if (matchesFence) {
                    String run = fence.group(1);
                    boolean closes = run.charAt(0) == fenceChar
                            && run.length() >= fenceLen
                            && fence.group(2).trim().isEmpty();
                    if (closes) {
                        inFence = false;
                    }
                }
                out.append(blankKeepLineEnding(line));
            } else if (matchesFence) {
                String run = fence.group(1);
                inFence = true;
                fenceChar = run.charAt(0);
                fenceLen = run.length();
                out.append(blankKeepLineEnding(line));
            } else {
                out.append(maskInlineCode(line));
            }
            if (i < lines.length - 1) {
                out.append('\n');
            }
        }
        return out.toString();
    }

    private static String blankKeepLineEnding(String line) {
        StringBuilder sb = new StringBuilder(line.length());
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            sb.append(c == '\r' ? '\r' : ' ');
        }
        return sb.toString();
    }

    private static String maskInlineCode(String line) {
        char[] chars = line.toCharArray();
        int i = 0;
        int n = chars.length;
        while (i < n) {
            if (chars[i] != '`') {
                i++;
                continue;
            }
            int runEnd = i;
            while (runEnd < n && chars[runEnd] == '`') {
                runEnd++;
            }
            int run = runEnd - i;
            int close = -1;
            int j = runEnd;
            while (j < n) {
                if (chars[j] == '`') {
                    int end = j;
                    while (end < n && chars[end] == '`') {
                        end++;
                    }
                    if (end - j == run) {
                        close = j;
                        break;
                    }
                    j = end;
                } else {
                    j++;
                }
            }
            if (close >= 0) {
                for (int p = i; p < close + run; p++) {
                    chars[p] = ' ';
                }
                i = close + run;
            } else {
                i = runEnd;
            }
        }
        return new String(chars);
    }

    private static void maskRange(char[] chars, int start, int end) {
        for (int i = start; i < end && i < chars.length; i++) {
            if (chars[i] != '\n' && chars[i] != '\r') {
                chars[i] = ' ';
            }
        }
    }

    // ------------------------------------------------------------------
    // 归一化与去重
    // ------------------------------------------------------------------

    private final class ExtractorRun {

        private final DocmostEndpoints endpoints;
        private final int limit;
        private final List<Candidate> occurrences = new ArrayList<>();
        private boolean truncatedWarned;

        private ExtractorRun(DocmostEndpoints endpoints, int limit) {
            this.endpoints = endpoints;
            this.limit = limit;
        }

        private void add(String rawUrl, String anchor, int position) {
            Candidate candidate = normalizeCandidate(rawUrl, anchor, endpoints, position);
            if (candidate != null) {
                occurrences.add(candidate);
            }
        }

        private List<ExtractedLink> finish() {
            // 按描述中的出现位置排序，保证外链顺序稳定且去重保留首次出现的 URL。
            occurrences.sort((left, right) -> Integer.compare(left.position, right.position));
            Map<String, Candidate> byExternalId = new LinkedHashMap<>();
            for (Candidate candidate : occurrences) {
                Candidate existing = byExternalId.get(candidate.externalId);
                if (existing != null) {
                    // 同一文档多次出现只保留一条；优先补全非 URL 的 Markdown 锚文本。
                    if (existing.anchorText == null && candidate.anchorText != null) {
                        existing.anchorText = candidate.anchorText;
                    }
                    continue;
                }
                if (byExternalId.size() >= limit) {
                    if (!truncatedWarned) {
                        truncatedWarned = true;
                        log.warn("docmost external links truncated at max={}", limit);
                    }
                    continue;
                }
                byExternalId.put(candidate.externalId, candidate);
            }
            List<ExtractedLink> result = new ArrayList<>(byExternalId.size());
            for (Candidate candidate : byExternalId.values()) {
                String fallback = fallbackTitle(candidate, endpoints);
                result.add(new ExtractedLink(
                        candidate.rawUrl,
                        candidate.url,
                        candidate.externalId,
                        candidate.pageId,
                        candidate.anchorText,
                        fallback));
            }
            return result;
        }
    }

    private Candidate normalizeCandidate(String rawUrl, String anchor,
            DocmostEndpoints endpoints, int position) {
        if (rawUrl == null) {
            return null;
        }
        String raw = rawUrl.trim();
        if (raw.startsWith("<") && raw.endsWith(">") && raw.length() > 2) {
            raw = raw.substring(1, raw.length() - 1).trim();
        }
        raw = stripTrailingPunctuation(raw);
        if (raw.isEmpty()) {
            return null;
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                return null;
            }
        }
        String work = raw;
        if (work.startsWith("//")) {
            work = endpoints.scheme() + ":" + work;
        } else if (!SCHEME_PREFIX.matcher(work).find()) {
            work = endpoints.scheme() + "://" + work;
        }
        Matcher matcher = ABSOLUTE_URL.matcher(work);
        if (!matcher.matches()) {
            return null;
        }
        String scheme = matcher.group(1).toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return null;
        }
        String authority = matcher.group(2);
        String path = matcher.group(3);
        String query = matcher.group(4);
        if (authority.isEmpty() || authority.indexOf('@') >= 0) {
            return null;
        }
        String host;
        int explicitPort = -1;
        int colon = authority.lastIndexOf(':');
        if (colon >= 0) {
            if (authority.indexOf(':') != colon) {
                return null;
            }
            host = authority.substring(0, colon);
            String portText = authority.substring(colon + 1);
            if (portText.isEmpty() || portText.length() > 5 || !portText.chars().allMatch(Character::isDigit)) {
                return null;
            }
            explicitPort = Integer.parseInt(portText);
            if (explicitPort < 1 || explicitPort > 65535) {
                return null;
            }
        } else {
            host = authority;
        }
        if (!host.equalsIgnoreCase(endpoints.host())) {
            return null;
        }
        if (!endpoints.allowsExplicitPort(explicitPort)) {
            return null;
        }
        if (path.isEmpty() || !hasDocumentPath(path)) {
            return null;
        }
        StringBuilder normalized = new StringBuilder(endpoints.origin()).append(path);
        if (query != null && !query.isEmpty()) {
            normalized.append('?').append(query);
        }
        String url = normalized.toString();
        if (url.length() > MAX_URL_LENGTH) {
            log.warn("docmost external link skipped: normalized URL exceeds {} chars", MAX_URL_LENGTH);
            return null;
        }
        String cleanAnchor = cleanAnchor(anchor);
        if (cleanAnchor != null && looksLikeUrl(cleanAnchor, endpoints)) {
            cleanAnchor = null;
        }
        String pageId = extractPageId(path);
        String externalId;
        if (pageId != null) {
            externalId = truncate(pageId, MAX_EXTERNAL_ID_LENGTH);
        } else {
            externalId = truncate(sha256Prefix(url), MAX_EXTERNAL_ID_LENGTH);
        }
        return new Candidate(raw, url, path, externalId, pageId, cleanAnchor, position);
    }

    private static boolean hasDocumentPath(String path) {
        for (int i = 1; i < path.length(); i++) {
            if (path.charAt(i) != '/') {
                return true;
            }
        }
        return false;
    }

    private static String stripTrailingPunctuation(String raw) {
        String value = raw;
        boolean changed = true;
        while (changed && !value.isEmpty()) {
            changed = false;
            while (!value.isEmpty()) {
                char last = value.charAt(value.length() - 1);
                if (TRAILING_PUNCTUATION.indexOf(last) >= 0) {
                    value = value.substring(0, value.length() - 1);
                    changed = true;
                } else {
                    break;
                }
            }
        }
        return value;
    }

    private static String extractPageId(String path) {
        String trimmed = path;
        while (trimmed.length() > 1 && trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        int slash = trimmed.lastIndexOf('/');
        String segment = slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
        if (segment.isBlank()) {
            return null;
        }
        Matcher matcher = PAGE_ID_SUFFIX.matcher(segment);
        if (matcher.matches()) {
            return matcher.group(1);
        }
        return segment;
    }

    private static String sha256Prefix(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 32);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private static String fallbackTitle(Candidate candidate, DocmostEndpoints endpoints) {
        if (candidate.anchorText != null && !candidate.anchorText.isBlank()
                && !looksLikeUrl(candidate.anchorText, endpoints)) {
            return truncate(candidate.anchorText, MAX_TITLE_LENGTH);
        }
        String fromPath = titleFromPath(candidate.path);
        if (fromPath != null) {
            return truncate(fromPath, MAX_TITLE_LENGTH);
        }
        return DEFAULT_TITLE;
    }

    private static String titleFromPath(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        String trimmed = path;
        while (trimmed.length() > 1 && trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        int slash = trimmed.lastIndexOf('/');
        String segment = slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
        if (segment.isBlank()) {
            return null;
        }
        try {
            String decoded = URLDecoder.decode(segment.replace("+", "%2B"),
                    StandardCharsets.UTF_8);
            if (!decoded.isBlank()) {
                segment = decoded;
            }
        } catch (IllegalArgumentException ignored) {
            // 非法百分号编码保留原文。
        }
        String cleaned = segment.replaceAll("[\\p{Cntrl}]+", " ").trim();
        return cleaned.isEmpty() ? null : cleaned;
    }

    private static String cleanAnchor(String raw) {
        if (raw == null) {
            return null;
        }
        String collapsed = raw.replaceAll("[\\r\\n\\t]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (collapsed.isEmpty()) {
            return null;
        }
        return truncate(collapsed, MAX_TITLE_LENGTH);
    }

    private static boolean looksLikeUrl(String text, DocmostEndpoints endpoints) {
        String lower = text.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")
                || lower.startsWith("//")) {
            return true;
        }
        String host = endpoints.host().toLowerCase(Locale.ROOT);
        if (lower.equals(host)
                || lower.startsWith(host + "/")
                || lower.startsWith(host + ":")
                || lower.startsWith(host + "?")
                || lower.startsWith(host + "#")) {
            return true;
        }
        if (SCHEME_PREFIX_FOR_ANCHOR.matcher(lower).find()) {
            return true;
        }
        return DOMAIN_LIKE.matcher(lower).matches();
    }

    static String truncate(String value, int maxCodePoints) {
        if (value == null) {
            return null;
        }
        if (value.codePointCount(0, value.length()) <= maxCodePoints) {
            return value;
        }
        int end = value.offsetByCodePoints(0, maxCodePoints);
        return value.substring(0, end);
    }

    private static final class Candidate {
        private final String rawUrl;
        private final String url;
        private final String path;
        private final String externalId;
        private final String pageId;
        private final int position;
        private String anchorText;

        private Candidate(String rawUrl, String url, String path, String externalId,
                String pageId, String anchorText, int position) {
            this.rawUrl = rawUrl;
            this.url = url;
            this.path = path;
            this.externalId = externalId;
            this.pageId = pageId;
            this.anchorText = anchorText;
            this.position = position;
        }
    }

    /**
     * 提取出的 Docmost 文档链接。
     *
     * @param rawUrl       描述中的原始链接文本
     * @param url          归一化后的跳转地址
     * @param externalId   文档唯一标识（优先路径中的 pageId/slugId，无法提取时为 URL SHA-256 前 32 位）
     * @param pageId       传给 Docmost 读取接口的页面标识；无法解析时为 null
     * @param anchorText   Markdown 锚文本（非 URL 时）
     * @param fallbackTitle 回退标题（锚文本 &gt; 路径末段 &gt; 「Docmost 文档」）
     */
    public record ExtractedLink(
            String rawUrl,
            String url,
            String externalId,
            String pageId,
            String anchorText,
            String fallbackTitle) {

        /** 归一化 URL 的别名，便于调用方语义化读取。 */
        public String normalizedUrl() {
            return url;
        }

        /** 回退标题的别名。 */
        public String title() {
            return fallbackTitle;
        }
    }
}
