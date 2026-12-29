package com.steadtrack.notification.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * @ 解析边界（设计 §6.1 / §4.5）。
 *
 * <p>纯单测：不启动 Spring，直接 new {@link MentionParser}。</p>
 */
class MentionParserTest {

    private final MentionParser parser = new MentionParser();

    @Test
    void parsesSimpleMention() {
        assertThat(parser.parseUsernames("@alice 请看下")).containsExactly("alice");
    }

    @Test
    void parsesMultipleMentionsInOrder() {
        assertThat(parser.parseUsernames("@alice 和 @bob_2 都看下"))
                .containsExactly("alice", "bob_2");
    }

    @Test
    void deduplicatesRepeatedMentions() {
        assertThat(parser.parseUsernames("@alice @alice @alice")).containsExactly("alice");
    }

    @Test
    void mentionAfterChineseTextIsParsed() {
        // 中文不属于 [A-Za-z0-9_-]，因此「你好@alice」是合法提及。
        assertThat(parser.parseUsernames("你好@alice")).containsExactly("alice");
    }

    @Test
    void mentionAfterPunctuationIsParsed() {
        assertThat(parser.parseUsernames("(@alice),@bob.")).containsExactly("alice", "bob");
    }

    @Test
    void emailAddressIsNotParsedAsMention() {
        // 前一个字符是字母，lookbehind 拒绝匹配。
        assertThat(parser.parseUsernames("联系 email@example.com")).isEmpty();
    }

    @Test
    void wordMiddleAtSignIsNotParsed() {
        assertThat(parser.parseUsernames("a@alice")).isEmpty();
        assertThat(parser.parseUsernames("alice@bob")).isEmpty();
    }

    @Test
    void hyphenAndUnderscoreArePartOfUsername() {
        // 连字符与下划线在用户名集合内，整体算一个提及。
        assertThat(parser.parseUsernames("@alice-b 与 @bob_c"))
                .containsExactly("alice-b", "bob_c");
    }

    @Test
    void tooShortUsernameIsIgnored() {
        assertThat(parser.parseUsernames("@a")).isEmpty();
    }

    @Test
    void tooLongUsernameIsIgnored() {
        String name = "a".repeat(33);
        assertThat(parser.parseUsernames("@" + name)).isEmpty();
    }

    @Test
    void uppercaseUsernameIsIgnored() {
        // 登录名规范为小写；大写不匹配正则。
        assertThat(parser.parseUsernames("@Alice")).isEmpty();
    }

    @Test
    void usernameWithInvalidCharsIsTruncatedAtBoundary() {
        // '.' 不在用户名集合内，因此只匹配到 alice。
        assertThat(parser.parseUsernames("@alice.bob")).containsExactly("alice");
    }

    @Test
    void escapedAtIsNotParsed() {
        assertThat(parser.parseUsernames("\\@alice 只是字面量")).isEmpty();
    }

    @Test
    void fencedCodeBlockIsNotParsed() {
        String body = """
                正常 @alice
                ```java
                String s = "@bob";
                ```
                结尾 @carol
                """;
        assertThat(parser.parseUsernames(body)).containsExactly("alice", "carol");
    }

    @Test
    void inlineCodeIsNotParsed() {
        assertThat(parser.parseUsernames("配置 `@alice` 然后 @bob"))
                .containsExactly("bob");
    }

    @Test
    void markdownLinkUrlIsNotParsed() {
        String body = "见 [文档](https://example.com/@alice) 与 @bob";
        assertThat(parser.parseUsernames(body)).containsExactly("bob");
    }

    @Test
    void truncatesInputToEightKilobytesBeforeParsing() {
        // 让 @bob 恰好落在截断点之后：截断前的内容必须长于 8192。
        String body = "@alice " + "x".repeat(MentionParser.MAX_INPUT_LENGTH) + " @bob";
        assertThat(parser.parseUsernames(body)).containsExactly("alice");
    }

    @Test
    void handlesNullAndBlank() {
        assertThat(parser.parseUsernames(null)).isEmpty();
        assertThat(parser.parseUsernames("   ")).isEmpty();
    }

    @Test
    void plainTextWithoutMentionReturnsEmpty() {
        assertThat(parser.parseUsernames("没有提及任何人")).isEqualTo(Set.of());
    }
}
