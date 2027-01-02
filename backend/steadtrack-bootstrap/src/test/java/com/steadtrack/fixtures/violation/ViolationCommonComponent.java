/**
 * 反例夹具（故意违规）：common 包中的类 import user 包。
 *
 * <p>仅用于 {@code ViolationDetectionTest} 验证 ArchUnit 依赖规则有效，
 * 不参与生产代码与 {@code ModuleDependencyTest}（后者排除测试类）。</p>
 */
package com.steadtrack.common.violation;

import com.steadtrack.user.violation.ViolationUserComponent;

public class ViolationCommonComponent {

    public String delegate() {
        return new ViolationUserComponent().name();
    }
}