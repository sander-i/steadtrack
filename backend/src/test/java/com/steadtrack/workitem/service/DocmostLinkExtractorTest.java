package com.steadtrack.workitem.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Docmost 链接提取单元测试（STEADTRACK-33）：语法覆盖、代码忽略、白名单/协议校验、
 * 归一化、去重、长度与数量限制、标题回退。
 */
class DocmostLinkExtractorTest {

    private final DocmostLinkExtractor extractor = configuredExtractor("https://docmost.example.com");

    private static DocmostLinkExtractor configuredExtractor(String baseUrl) {
        DocmostProperties properties = new DocmostProperties();
        properties.setBaseUrl(baseUrl);
        return new DocmostLinkExtractor(properties);
    }

    @Test
    void extractsMarkdownAutolinkBareAndSchemalessInOrder() {
        String description = """
                1. [需求详细设计](https://docmost.example.com/s/space/p/design-abc1234567)
                2. <https://docmost.example.com/s/space/p/api-11223344>
                3. https://docmost.example.com/docs/space/guide-99887766?tab=1#section
                4. docmost.example.com/p/task-55667788。
                """;
        List<DocmostLinkExtractor.ExtractedLink> links = extractor.extract(description);
        assertThat(links).hasSize(4);
        assertThat(links.get(0).url())
                .isEqualTo("https://docmost.example.com/s/space/p/design-abc1234567");
        assertThat(links.get(0).fallbackTitle()).isEqualTo("需求详细设计");
        assertThat(links.get(1).url()).isEqualTo("https://docmost.example.com/s/space/p/api-11223344");
        assertThat(links.get(1).fallbackTitle()).isEqualTo("api-11223344");
        assertThat(links.get(2).url())
                .isEqualTo("https://docmost.example.com/docs/space/guide-99887766?tab=1");
        assertThat(links.get(3).url()).isEqualTo("https://docmost.example.com/p/task-55667788");
    }

    @Test
    void ignoresFencedCodeBlocksAndInlineCode() {
        String description = """
                正文 [保留](https://docmost.example.com/p/keep-12345678)

                ```md
                [示例](https://docmost.example.com/p/fenced-12345678)
                https://docmost.example.com/p/fenced2-12345678
                ```

                行内 `https://docmost.example.com/p/inline-12345678` 忽略，
                以及 ``docmost.example.com/p/inline2-12345678`` 忽略。

                ~~~
                https://docmost.example.com/p/tilde-12345678
                ~~~
                """;
        List<DocmostLinkExtractor.ExtractedLink> links = extractor.extract(description);
        assertThat(links).extracting(DocmostLinkExtractor.ExtractedLink::url)
                .containsExactly("https://docmost.example.com/p/keep-12345678");
    }

    @Test
    void rejectsNonWhitelistedHostsProtocolsUserInfoAndPortMismatch() {
        String description = """
                [evil](https://docmost.example.com.evil.com/p/abc-12345678)
                [sub](https://sub.docmost.example.com/p/abc-12345678)
                [user](https://user:pass@docmost.example.com/p/abc-12345678)
                [js](javascript:alert(1))
                [data](data:text/html,https://docmost.example.com/p/abc-12345678)
                [ftp](ftp://docmost.example.com/p/abc-12345678)
                [port](https://docmost.example.com:4443/p/abc-12345678)
                [root](https://docmost.example.com/)
                [empty](https://docmost.example.com)
                https://docmost.example.com.evil.com/p/abc-12345678
                https://evil.com/?next=https://docmost.example.com/p/abc-12345678
                """;
        assertThat(extractor.extract(description)).isEmpty();
    }

    @Test
    void normalizesHttpToConfiguredHttpsOrigin() {
        List<DocmostLinkExtractor.ExtractedLink> links = extractor.extract(
                "http://docmost.example.com/p/doc-12345678");
        assertThat(links).hasSize(1);
        assertThat(links.get(0).url()).isEqualTo("https://docmost.example.com/p/doc-12345678");
    }

    @Test
    void normalizesFragmentTrailingPunctuationAndSpaces() {
        String description = "见 [文档](  https://docmost.example.com/s/space/p/norm-12345678?x=1&y=2#heading  ) ，"
                + "以及 (https://docmost.example.com/p/plain-87654321).";
        List<DocmostLinkExtractor.ExtractedLink> links = extractor.extract(description);
        assertThat(links).extracting(DocmostLinkExtractor.ExtractedLink::url)
                .containsExactly(
                        "https://docmost.example.com/s/space/p/norm-12345678?x=1&y=2",
                        "https://docmost.example.com/p/plain-87654321");
    }

    @Test
    void deduplicatesSameDocumentAndPrefersAnchorFromLaterOccurrence() {
        String description = """
                https://docmost.example.com/s/space/p/same-12345678?tab=1
                再加一次 [真正的锚文本](https://docmost.example.com/s/space/p/same-12345678#top)
                以及 docmost.example.com/s/space/p/same-12345678
                """;
        List<DocmostLinkExtractor.ExtractedLink> links = extractor.extract(description);
        assertThat(links).hasSize(1);
        assertThat(links.get(0).externalId()).isEqualTo("12345678");
        assertThat(links.get(0).url()).isEqualTo("https://docmost.example.com/s/space/p/same-12345678?tab=1");
        assertThat(links.get(0).fallbackTitle()).isEqualTo("真正的锚文本");
    }

    @Test
    void titleFallbackPriorityIsAnchorThenPathThenDefault() {
        List<DocmostLinkExtractor.ExtractedLink> links = extractor.extract("""
                [图例](https://docmost.example.com/p/ignored-11111111)
                [https://docmost.example.com/p/ignored-11111111](https://docmost.example.com/p/noanchor-22222222)
                https://docmost.example.com/p/%E9%9C%80%E6%B1%82%E8%AE%BE%E8%AE%A1-abcdef12
                """);
        assertThat(links).hasSize(3);
        assertThat(links.get(0).fallbackTitle()).isEqualTo("图例");
        assertThat(links.get(1).fallbackTitle()).isEqualTo("noanchor-22222222");
        assertThat(links.get(2).fallbackTitle()).isEqualTo("需求设计-abcdef12");
    }

    @Test
    void truncatesUrlsOver1000CharsAndLinksOver50() {
        String longSegment = "a".repeat(1100);
        assertThat(extractor.extract("https://docmost.example.com/p/" + longSegment)).isEmpty();

        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 55; i++) {
            many.append("https://docmost.example.com/p/doc-").append(String.format("%08d", i))
                    .append('\n');
        }
        List<DocmostLinkExtractor.ExtractedLink> links = extractor.extract(many.toString());
        assertThat(links).hasSize(DocmostLinkExtractor.MAX_LINKS);
    }

    @Test
    void truncatesLongTitleTo256CodePoints() {
        String longAnchor = "文".repeat(300);
        List<DocmostLinkExtractor.ExtractedLink> links = extractor.extract(
                "[" + longAnchor + "](https://docmost.example.com/p/long-12345678)");
        assertThat(links).hasSize(1);
        assertThat(links.get(0).fallbackTitle()).hasSize(256);
    }

    @Test
    void handlesNullAndBlankDescriptions() {
        assertThat(extractor.extract(null)).isEmpty();
        assertThat(extractor.extract("  ")).isEmpty();
        assertThat(extractor.extract("没有链接的描述")).isEmpty();
    }

    @Test
    void customBaseUrlWhitelistsOnlyConfiguredHost() {
        List<DocmostLinkExtractor.ExtractedLink> links = extractor.extract(
                "https://docs.example.com/s/a/p/x-12345678 and https://docmost.example.com/p/y-12345678",
                "https://docs.example.com", 50);
        assertThat(links).hasSize(1);
        assertThat(links.get(0).url()).isEqualTo("https://docs.example.com/s/a/p/x-12345678");
    }

    @Test
    void blankBaseUrlDisablesExtraction() {
        DocmostLinkExtractor unconfigured = new DocmostLinkExtractor();
        assertThat(unconfigured.extract("https://docmost.example.com/p/x-12345678")).isEmpty();
    }

    @Test
    void customLocalhostBaseUrlDetectsConfiguredHostAnchorTextAsUrl() {
        List<DocmostLinkExtractor.ExtractedLink> links = extractor.extract(
                "[localhost:8080/p/x-12345678](http://localhost:8080/p/x-12345678)",
                "http://localhost:8080", 50);
        assertThat(links).hasSize(1);
        assertThat(links.get(0).anchorText()).isNull();
        assertThat(links.get(0).url()).isEqualTo("http://localhost:8080/p/x-12345678");
    }
}
