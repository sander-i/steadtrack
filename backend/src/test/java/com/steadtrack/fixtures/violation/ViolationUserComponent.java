/**
 * 反例夹具（故意违规）：user 包中的类，被 common.violation 包引用。
 *
 * <p>该文件物理位于 {@code src/test/java/com/steadtrack/fixtures/violation/}，
 * 由 {@code ViolationDetectionTest} 显式导入，用于证明 ArchUnit 规则确实能检出跨模块违规。</p>
 */
package com.steadtrack.user.violation;

public class ViolationUserComponent {

    public String name() {
        return "violation-user";
    }
}