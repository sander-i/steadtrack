package com.steadtrack.integration.core.webhook;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 有界缓存原始请求体的 {@link HttpServletRequestWrapper}，供 Webhook 验签与 Controller 二次读取。
 */
public final class CachedBodyHttpServletRequest extends HttpServletRequestWrapper {

    private final byte[] cachedBody;

    /**
     * 读取并缓存请求体（超限直接抛出 {@link PayloadTooLargeException}）。
     *
     * @param request 原始请求
     * @param maxBodyBytes 最大允许字节数
     * @throws IOException 读取失败时抛出
     */
    public CachedBodyHttpServletRequest(HttpServletRequest request, int maxBodyBytes) throws IOException {
        super(request);
        int limit = Math.max(1024, maxBodyBytes);
        try (InputStream in = request.getInputStream();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > limit) {
                    throw new PayloadTooLargeException("Webhook 请求体超过上限 " + limit + " 字节");
                }
                out.write(buffer, 0, read);
            }
            this.cachedBody = out.toByteArray();
        }
    }

    /**
     * 返回缓存请求体副本。
     *
     * @return 请求体字节数组副本
     */
    public byte[] getCachedBody() {
        return cachedBody.clone();
    }

    @Override
    public ServletInputStream getInputStream() {
        ByteArrayInputStream delegate = new ByteArrayInputStream(cachedBody);
        return new ServletInputStream() {
            @Override
            public boolean isFinished() {
                return delegate.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener readListener) {
                // 同步缓存流无需异步监听器
            }

            @Override
            public int read() {
                return delegate.read();
            }
        };
    }

    @Override
    public BufferedReader getReader() {
        return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
    }

    /**
     * 请求体超限异常。
     */
    public static final class PayloadTooLargeException extends RuntimeException {
        public PayloadTooLargeException(String message) {
            super(message);
        }
    }
}
