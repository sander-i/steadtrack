/**
 * 反例夹具（故意违规）：Provider 实现类绕过治理层直接创建 {@link java.net.http.HttpClient}。
 *
 * <p>仅用于 {@code ViolationDetectionTest} 验证 {@code providersMustNotBypassGovernedHttp}
 * 规则有效。</p>
 */
package com.steadtrack.provider.scm.violation;

import java.net.http.HttpClient;

public class ViolationProviderHttpClientComponent {

    public String ping() {
        HttpClient client = HttpClient.newHttpClient();
        return client.version().name();
    }
}
