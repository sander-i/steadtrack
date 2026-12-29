// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * CSV 写出工具（架构设计 §6.10 / RFC 4180）。
 *
 * <ul>
 *   <li>字段含逗号、双引号、CR/LF 时整体加引号，内部 {@code "} 转 {@code ""}；</li>
 *   <li>空值输出空串；</li>
 *   <li>行尾统一 CRLF；</li>
 *   <li>文件以 UTF-8 BOM 开头（防 Excel 中文乱码），口径说明行以 {@code #} 开头。</li>
 * </ul>
 */
public final class CsvUtils {

    /** UTF-8 BOM（Excel 识别 UTF-8 的标记）。 */
    public static final char BOM = (char) 0xFEFF;

    /** RFC 4180 行分隔符。 */
    public static final String CRLF = "\r\n";

    /** 文件日期后缀格式。 */
    private static final DateTimeFormatter FILE_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private CsvUtils() {
    }

    /**
     * RFC 4180 转义：null → 空串；含 {@code , " CR LF} 时加引号并把 {@code "} 翻倍。
     */
    public static String escape(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        boolean needsQuoting = false;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == ',' || ch == '"' || ch == '\r' || ch == '\n') {
                needsQuoting = true;
                break;
            }
        }
        if (!needsQuoting) {
            return value;
        }
        return '"' + value.replace("\"", "\"\"") + '"';
    }

    /**
     * 组装一行 CSV（含 CRLF）。
     */
    public static String row(List<String> values) {
        StringBuilder out = new StringBuilder(values.size() * 8 + 2);
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(escape(values.get(i)));
        }
        return out.append(CRLF).toString();
    }

    /**
     * 组装一条口径说明行：以 {@code #} 开头；换行替换为空格，避免破坏行结构。
     */
    public static String comment(String text) {
        String singleLine = text == null ? "" : text.replace('\r', ' ').replace('\n', ' ');
        return "# " + singleLine + CRLF;
    }

    /**
     * 导出文件名：{@code steadtrack-{type}-{projectKey|ALL}-{yyyyMMdd}.csv}。
     */
    public static String fileName(String type, String projectKey, LocalDate date) {
        String project = projectKey == null || projectKey.isBlank() ? "ALL" : projectKey.trim();
        return "steadtrack-" + type + "-" + project + "-" + FILE_DATE.format(date) + ".csv";
    }

    /**
     * {@code Content-Disposition}：同时给 {@code filename} 与 RFC 5987 的
     * {@code filename*=UTF-8''} 形式（文件名当前为 ASCII，仍按规范编码）。
     */
    public static String contentDisposition(String fileName) {
        String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8)
                .replace("+", "%20");
        return "attachment; filename=\"" + fileName + "\"; filename*=UTF-8''" + encoded;
    }
}