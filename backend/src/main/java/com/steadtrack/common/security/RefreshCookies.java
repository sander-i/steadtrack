// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseCookie;

/**
 * refresh 令牌 Cookie 的统一构造（登录、刷新、改密复用）。
 *
 * <p>策略：httpOnly + Secure + SameSite=Strict，Path 限定为 {@code /api/v1/auth}，
 * 避免 refresh 令牌随普通 API 请求发送。改密接口虽然不在该 Path 下，但响应的
 * {@code Set-Cookie} 仍可写入该 Path，用于替换当前设备的 refresh 令牌。</p>
 */
public final class RefreshCookies {

    /** Cookie 名。 */
    public static final String NAME = "steadtrack_rt";

    /** Cookie Path：只随认证请求发送。 */
    public static final String PATH = "/api/v1/auth";

    /**
     * 会话提示 Cookie 名：非 HttpOnly，仅供前端判断「可能存在 refresh 会话」，
     * 避免无会话时探测 {@code /auth/refresh} 产生 401 与控制台报错。
     */
    public static final String HINT_NAME = "steadtrack_rt_hint";

    /** 会话提示 Cookie Path：任意页面均可读取。 */
    public static final String HINT_PATH = "/";

    private RefreshCookies() {
    }

    /**
     * 构造写入 refresh 令牌的 Cookie。
     *
     * @param rawToken      明文令牌
     * @param maxAgeSeconds 存活秒数
     * @param secure        是否要求 HTTPS（开发环境为 false）
     */
    public static ResponseCookie issue(String rawToken, long maxAgeSeconds, boolean secure) {
        return ResponseCookie.from(NAME, rawToken)
                .httpOnly(true)
                .secure(secure)
                .sameSite("Strict")
                .path(PATH)
                .maxAge(maxAgeSeconds)
                .build();
    }

    /**
     * 构造清除 refresh 令牌的 Cookie（Max-Age=0）。
     */
    public static ResponseCookie clear(boolean secure) {
        return ResponseCookie.from(NAME, "")
                .httpOnly(true)
                .secure(secure)
                .sameSite("Strict")
                .path(PATH)
                .maxAge(0)
                .build();
    }

    /**
     * 构造会话提示 Cookie：与 refresh 同寿命，非 HttpOnly，供前端读取。
     *
     * @param maxAgeSeconds 存活秒数，与 refresh 保持一致
     * @param secure        是否要求 HTTPS
     */
    public static ResponseCookie issueHint(long maxAgeSeconds, boolean secure) {
        return ResponseCookie.from(HINT_NAME, "1")
                .httpOnly(false)
                .secure(secure)
                .sameSite("Strict")
                .path(HINT_PATH)
                .maxAge(maxAgeSeconds)
                .build();
    }

    /**
     * 构造清除会话提示 Cookie（Max-Age=0）。
     */
    public static ResponseCookie clearHint(boolean secure) {
        return ResponseCookie.from(HINT_NAME, "")
                .httpOnly(false)
                .secure(secure)
                .sameSite("Strict")
                .path(HINT_PATH)
                .maxAge(0)
                .build();
    }

    /**
     * 从请求中读取 refresh 明文；不存在返回 {@code null}。
     */
    public static String read(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (NAME.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }
}
