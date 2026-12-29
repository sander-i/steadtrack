/**
 * 反例夹具（故意违规）：notification 包中的类依赖白名单之外的库。
 *
 * <p>仅用于 {@code ViolationDetectionTest} 验证 {@code notificationDependsOnlyOnAllowed}
 * 白名单规则有效；不参与生产代码与 {@code ModuleDependencyTest}（后者排除测试类）。</p>
 */
package com.steadtrack.notification.violation;

import org.assertj.core.api.Assertions;

public class ViolationNotificationComponent {

    public void check() {
        Assertions.assertThat(true).isTrue();
    }
}
