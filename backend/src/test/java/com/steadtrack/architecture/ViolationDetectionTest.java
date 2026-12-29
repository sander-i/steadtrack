package com.steadtrack.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.steadtrack.common.violation.ViolationCommonComponent;
import com.steadtrack.notification.violation.ViolationNotificationComponent;
import com.steadtrack.user.violation.ViolationUserComponent;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

/**
 * 反例测试，证明 ArchUnit 能检出跨模块违规。
 *
 * <p>M3 增补 notification 白名单反例：{@code ViolationNotificationComponent} 依赖
 * {@code org.assertj}，不在 notification 允许清单内，规则必须报错。</p>
 */
class ViolationDetectionTest {

    @Test
    void commonDependingOnUserIsDetected() {
        JavaClasses classes = new ClassFileImporter()
                .importClasses(ViolationCommonComponent.class, ViolationUserComponent.class);

        ArchRule rule = noClasses()
                .that().resideInAPackage("com.steadtrack.common..")
                .should().dependOnClassesThat().resideInAnyPackage("com.steadtrack.user..");

        assertThatThrownBy(() -> rule.check(classes))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("ViolationCommonComponent")
                .hasMessageContaining("com.steadtrack.user.violation.ViolationUserComponent");
    }

    @Test
    void notificationDependingOnDisallowedLibraryIsDetected() {
        JavaClasses classes = new ClassFileImporter()
                .importClasses(ViolationNotificationComponent.class);

        ArchRule rule = classes()
                .that().resideInAPackage("com.steadtrack.notification..")
                .should().onlyDependOnClassesThat().resideInAnyPackage(
                        "com.steadtrack.notification..", "com.steadtrack.workitem..",
                        "com.steadtrack.project..", "com.steadtrack.user..", "com.steadtrack.common..",
                        "com.fasterxml..", "java..", "org.springframework..",
                        "com.baomidou..", "lombok..", "org.slf4j..");

        assertThatThrownBy(() -> rule.check(classes))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("ViolationNotificationComponent")
                .hasMessageContaining("org.assertj");
    }
}
