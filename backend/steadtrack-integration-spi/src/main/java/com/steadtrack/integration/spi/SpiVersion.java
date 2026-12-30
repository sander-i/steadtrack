package com.steadtrack.integration.spi;

import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SPI 契约版本号与 SemVer 兼容范围校验工具。
 *
 * <p>纯 Java 21 实现，仅支持标准 {@code major.minor.patch} 语义化版本格式。
 */
public final class SpiVersion {

    /**
     * 当前 SPI 契约版本号。
     */
    public static final String CURRENT = "1.0.0";

    private static final Pattern VERSION_PATTERN =
            Pattern.compile("^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)$");

    private static final Pattern TOKEN_PATTERN =
            Pattern.compile("^(>=|<=|>|<|=|\\^)?((?:0|[1-9]\\d*)\\.(?:0|[1-9]\\d*)\\.(?:0|[1-9]\\d*))$");

    private SpiVersion() {
    }

    /**
     * 判断当前 SPI 版本 {@link #CURRENT} 是否满足指定版本范围要求。
     *
     * <p>支持以下语法：
     * <ul>
     *   <li>精确版本：例如 {@code "1.0.0"} 或 {@code "=1.0.0"}</li>
     *   <li>比较器范围（空白或逗号分隔）：例如 {@code ">=1.0.0 <2.0.0"}、{@code ">=1.0.0, <2.0.0"}、{@code ">1.0.0"}、{@code "<=1.2.0"}</li>
     *   <li>插入符范围：例如 {@code "^1.0.0"} 等价于 {@code ">=1.0.0 <2.0.0"}；{@code "^0.2.3"} 等价于 {@code ">=0.2.3 <0.3.0"}；{@code "^0.0.3"} 等价于 {@code ">=0.0.3 <0.0.4"}</li>
     *   <li>通配符：{@code "*"} 表示匹配任意合法语义化版本</li>
     * </ul>
     *
     * <p>{@code null}、空白字符串或格式非法的范围表达式一律返回 {@code false}。
     *
     * @param requiredRange 要求的版本范围表达式
     * @return 若当前版本兼容则返回 {@code true}，否则返回 {@code false}
     */
    public static boolean isCompatible(String requiredRange) {
        return isCompatible(CURRENT, requiredRange);
    }

    /**
     * 判断给定版本号是否满足指定版本范围要求。
     *
     * <p>{@code currentVersion} 为 {@code null}、空白或非标准 {@code major.minor.patch} 格式时返回 {@code false}；
     * {@code requiredRange} 为 {@code null}、空白或格式非法时同样返回 {@code false}。
     *
     * @param currentVersion 待校验的当前语义化版本号
     * @param requiredRange 要求的版本范围表达式
     * @return 若满足全部约束则返回 {@code true}，否则返回 {@code false}
     */
    public static boolean isCompatible(String currentVersion, String requiredRange) {
        SemVer current = parseVersion(currentVersion);
        if (current == null || requiredRange == null) {
            return false;
        }
        String trimmed = requiredRange.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        if ("*".equals(trimmed)) {
            return true;
        }

        String normalized = trimmed.replace(',', ' ').trim();
        if (normalized.isEmpty()) {
            return false;
        }
        String[] tokens = normalized.split("\\s+");
        for (String token : tokens) {
            if (!matchesToken(current, token)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesToken(SemVer current, String token) {
        Matcher matcher = TOKEN_PATTERN.matcher(token);
        if (!matcher.matches()) {
            return false;
        }
        String op = matcher.group(1);
        SemVer target = parseVersion(matcher.group(2));
        if (target == null) {
            return false;
        }
        if (op == null || "=".equals(op)) {
            return current.compareTo(target) == 0;
        }
        return switch (op) {
            case ">=" -> current.compareTo(target) >= 0;
            case "<=" -> current.compareTo(target) <= 0;
            case ">" -> current.compareTo(target) > 0;
            case "<" -> current.compareTo(target) < 0;
            case "^" -> matchesCaret(current, target);
            default -> false;
        };
    }

    private static boolean matchesCaret(SemVer current, SemVer target) {
        if (current.compareTo(target) < 0) {
            return false;
        }
        SemVer upperExclusive;
        if (target.major() > 0) {
            upperExclusive = new SemVer(target.major() + 1, 0, 0);
        } else if (target.minor() > 0) {
            upperExclusive = new SemVer(0, target.minor() + 1, 0);
        } else {
            upperExclusive = new SemVer(0, 0, target.patch() + 1);
        }
        return current.compareTo(upperExclusive) < 0;
    }

    private static SemVer parseVersion(String version) {
        if (version == null) {
            return null;
        }
        String trimmed = version.trim();
        Matcher matcher = VERSION_PATTERN.matcher(trimmed);
        if (!matcher.matches()) {
            return null;
        }
        try {
            int major = Integer.parseInt(matcher.group(1));
            int minor = Integer.parseInt(matcher.group(2));
            int patch = Integer.parseInt(matcher.group(3));
            return new SemVer(major, minor, patch);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private record SemVer(int major, int minor, int patch) implements Comparable<SemVer> {

        @Override
        public int compareTo(SemVer other) {
            Objects.requireNonNull(other, "other must not be null");
            int cmp = Integer.compare(this.major, other.major);
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(this.minor, other.minor);
            if (cmp != 0) {
                return cmp;
            }
            return Integer.compare(this.patch, other.patch);
        }
    }
}
