/**
 * 反例夹具（故意违规）：业务模块 release 直接依赖 provider 实现包。
 *
 * <p>仅用于 {@code ViolationDetectionTest} 验证 {@code platformMustNotDependOnProviders}
 * 规则有效。</p>
 */
package com.steadtrack.release.violation;

import com.steadtrack.provider.scm.violation.ViolationProviderHttpClientComponent;

public class ViolationReleaseProviderComponent {

    public String call() {
        return new ViolationProviderHttpClientComponent().ping();
    }
}
