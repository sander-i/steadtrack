package com.steadtrack.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.steadtrack.common.violation.ViolationCommonComponent;
import com.steadtrack.integration.spi.violation.ViolationSpiSpringComponent;
import com.steadtrack.notification.violation.ViolationNotificationComponent;
import com.steadtrack.provider.scm.violation.ViolationProviderHttpClientComponent;
import com.steadtrack.release.violation.ViolationReleaseProviderComponent;
import com.steadtrack.user.violation.ViolationUserComponent;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

/**
 * 反例测试，证明 ArchUnit 能检出跨模块与插件化边界违规。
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

    @Test
    void spiDependingOnSpringIsDetected() {
        JavaClasses classes = new ClassFileImporter()
                .importClasses(ViolationSpiSpringComponent.class);

        ArchRule rule = ModuleDependencyTest.spiMustBePureJavaAndFrameworkFree;

        assertThatThrownBy(() -> rule.check(classes))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("ViolationSpiSpringComponent")
                .hasMessageContaining("org.springframework");
    }

    @Test
    void platformDependingOnProviderIsDetected() {
        JavaClasses classes = new ClassFileImporter()
                .importClasses(ViolationReleaseProviderComponent.class,
                        ViolationProviderHttpClientComponent.class);

        ArchRule rule = ModuleDependencyTest.platformMustNotDependOnProviders;

        assertThatThrownBy(() -> rule.check(classes))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("ViolationReleaseProviderComponent")
                .hasMessageContaining("ViolationProviderHttpClientComponent");
    }

    @Test
    void providerBypassingGovernedHttpClientIsDetected() {
        JavaClasses classes = new ClassFileImporter()
                .importClasses(ViolationProviderHttpClientComponent.class);

        ArchRule rule = ModuleDependencyTest.providersMustNotBypassGovernedHttp;

        assertThatThrownBy(() -> rule.check(classes))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("ViolationProviderHttpClientComponent")
                .hasMessageContaining("java.net.http.HttpClient");
    }
}
