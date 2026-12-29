// SPDX-License-Identifier: MIT
package com.steadtrack.common.util;

import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 为单个 {@link HttpClient.Builder} 配置附加 CA 信任（合并自定义 PEM CA 与 JVM 默认信任库），
 * 既可验证内网私有 CA 证书链，又不破坏公网 HTTPS 证书校验，且不修改 JVM 全局 truststore。
 */
public final class TlsHttpClients {

    private static final Logger log = LoggerFactory.getLogger(TlsHttpClients.class);

    private TlsHttpClients() {
    }

    /**
     * 从 PEM CA 文件构建复合 SSLContext（自定义 CA + JVM 默认信任库）并应用到 builder。
     *
     * <p>文件缺失或内容无效时记录完整路径与异常原因，保持 builder 原信任库以免阻断服务启动。</p>
     */
    public static HttpClient.Builder applyCaCert(HttpClient.Builder builder, String caPath) {
        SSLContext sslContext = loadSslContext(caPath);
        if (sslContext == null) {
            return builder;
        }
        SSLParameters sslParameters = new SSLParameters();
        sslParameters.setEndpointIdentificationAlgorithm("HTTPS");
        return builder.sslContext(sslContext).sslParameters(sslParameters);
    }

    /**
     * 加载自定义 CA 与 JVM 默认信任库合并后的 {@link SSLContext}；失败返回 {@code null}。
     */
    public static SSLContext loadSslContext(String caPath) {
        try (InputStream in = Files.newInputStream(Path.of(caPath))) {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certs = factory.generateCertificates(in);
            if (certs.isEmpty()) {
                throw new IllegalArgumentException("CA 证书文件为空");
            }
            KeyStore customTrustStore = KeyStore.getInstance(KeyStore.getDefaultType());
            customTrustStore.load(null, null);
            int index = 0;
            for (Certificate cert : certs) {
                if (cert instanceof X509Certificate) {
                    customTrustStore.setCertificateEntry("custom-ca-" + index++, cert);
                }
            }
            if (index == 0) {
                throw new IllegalArgumentException("未找到有效的 X.509 CA 证书");
            }
            X509TrustManager customTm = firstX509TrustManager(customTrustStore);
            X509TrustManager defaultTm = firstX509TrustManager(null);
            List<X509TrustManager> delegates = new ArrayList<>();
            if (customTm != null) {
                delegates.add(customTm);
            }
            if (defaultTm != null) {
                delegates.add(defaultTm);
            }
            if (delegates.isEmpty()) {
                throw new IllegalStateException("未找到可用的 X509TrustManager");
            }
            TrustManager combined = new CompositeX509TrustManager(delegates);
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, new TrustManager[] {combined}, null);
            log.info("自定义 CA 证书加载成功 path={} certCount={} mergedDefaultTrustStore={}",
                    caPath, index, defaultTm != null);
            return sslContext;
        } catch (Exception ex) {
            log.error("自定义 CA 证书加载失败（将回退 JVM 默认信任库，内网 HTTPS 可能握手失败）path={} err={} msg={}",
                    caPath, ex.getClass().getSimpleName(), ex.getMessage());
            return null;
        }
    }

    private static X509TrustManager firstX509TrustManager(KeyStore keyStore) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(keyStore);
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager x509) {
                return x509;
            }
        }
        return null;
    }

    /** 依次尝试多个 X509TrustManager，任一信任即通过。 */
    private static final class CompositeX509TrustManager implements X509TrustManager {

        private final List<X509TrustManager> delegates;

        private CompositeX509TrustManager(List<X509TrustManager> delegates) {
            this.delegates = List.copyOf(delegates);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            CertificateException last = null;
            for (X509TrustManager tm : delegates) {
                try {
                    tm.checkClientTrusted(chain, authType);
                    return;
                } catch (CertificateException ex) {
                    last = ex;
                }
            }
            if (last != null) {
                throw last;
            }
            throw new CertificateException("无可用的客户端证书信任管理器");
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            CertificateException last = null;
            for (X509TrustManager tm : delegates) {
                try {
                    tm.checkServerTrusted(chain, authType);
                    return;
                } catch (CertificateException ex) {
                    last = ex;
                }
            }
            if (last != null) {
                throw last;
            }
            throw new CertificateException("无可用的服务端证书信任管理器");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            List<X509Certificate> issuers = new ArrayList<>();
            for (X509TrustManager tm : delegates) {
                X509Certificate[] accepted = tm.getAcceptedIssuers();
                if (accepted != null) {
                    issuers.addAll(Arrays.asList(accepted));
                }
            }
            return issuers.toArray(new X509Certificate[0]);
        }
    }
}
