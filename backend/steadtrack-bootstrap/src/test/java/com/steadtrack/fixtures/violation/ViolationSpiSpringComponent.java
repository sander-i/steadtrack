/**
 * 反例夹具（故意违规）：SPI 包中的类依赖 Spring 框架。
 *
 * <p>仅用于 {@code ViolationDetectionTest} 验证 {@code spiMustBePureJavaAndFrameworkFree}
 * 规则有效，不参与生产代码与 {@code ModuleDependencyTest}。</p>
 */
package com.steadtrack.integration.spi.violation;

import org.springframework.util.StringUtils;

public class ViolationSpiSpringComponent {

    public boolean hasText(String value) {
        return StringUtils.hasText(value);
    }
}
