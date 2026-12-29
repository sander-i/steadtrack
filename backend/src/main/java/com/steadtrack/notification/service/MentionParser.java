// SPDX-License-Identifier: MIT
package com.steadtrack.notification.service;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @ 提及解析（设计 §4.5）。
 *
 * <p>纯函数、无 Spring 依赖，便于单测。流程：截断 → 移除围栏代码块 →
 * 移除行内代码 → 移除 Markdown 链接 URL → 移除 {@code \@} 转义 → 跑正则。
 * 不做完整 Markdown 解析：成本高且无必要（设计 §4.5 明确）。</p>
 *
 * <p>正则两侧的 lookaround 保证「词中间不算提及」：{@code email@example.com}
 * 不会匹配 {@code @example}。用户名规则为登录名：小写字母数字开头，
 * 后接字母数字/下划线/连字符，总长 2–32。</p>
 */
public class MentionParser {

    /** 解析前截断长度；防止超长正文上的正则回溯（设计 §4.5 / R-03）。 */
    static final int MAX_INPUT_LENGTH = 8192;

    /** 用户名 2–32 位：首字符必须是字母数字，其后允许 - 和 _。 */
    private static final Pattern MENTION_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9_-])@([a-z0-9][a-z0-9_-]{1,31})(?![A-Za-z0-9_-])");

    /** ``` 围栏代码块（含可选语言标记）；DOTALL 让 . 匹配换行，兼容行内三反引号。 */
    private static final Pattern FENCED_CODE =
            Pattern.compile("```.*?```", Pattern.DOTALL);

    /** 行内代码：`...`（不跨行）。 */
    private static final Pattern INLINE_CODE = Pattern.compile("`[^`\\n]*`");

    /** Markdown 链接 {@code [text](url)}：只移除 URL 部分，保留可见文字。 */
    private static final Pattern LINK_URL = Pattern.compile("\\]\\([^)]*\\)");

    /** 转义的 @：{@code \@} 不是提及。 */
    private static final Pattern ESCAPED_AT = Pattern.compile("\\\\@");

    /**
     * 提取正文中的提及登录名（小写、去重、保持出现顺序）。
     *
     * @param markdownBody 评论正文；null/空白返回空集合
     */
    public Set<String> parseUsernames(String markdownBody) {
        if (markdownBody == null || markdownBody.isBlank()) {
            return Set.of();
        }
        String text = markdownBody.length() > MAX_INPUT_LENGTH
                ? markdownBody.substring(0, MAX_INPUT_LENGTH) : markdownBody;

        // 顺序有讲究：先整体去掉代码块，再处理行内代码与链接，最后去掉转义，
        // 避免把代码里的 @ 或链接 URL 里的 @ 误当提及。
        text = FENCED_CODE.matcher(text).replaceAll(" ");
        text = INLINE_CODE.matcher(text).replaceAll(" ");
        text = LINK_URL.matcher(text).replaceAll("]");
        text = ESCAPED_AT.matcher(text).replaceAll(" ");

        Set<String> usernames = new LinkedHashSet<>();
        Matcher matcher = MENTION_PATTERN.matcher(text);
        while (matcher.find()) {
            usernames.add(matcher.group(1));
        }
        return usernames;
    }
}
