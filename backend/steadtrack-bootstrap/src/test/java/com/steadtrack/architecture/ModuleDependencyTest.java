package com.steadtrack.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/**
 * 模块依赖矩阵与六边形插件架构守卫（架构设计 §4.1、六边形插件化集成架构设计 §4.3）。
 *
 * <p>行 = 依赖方，列 = 被依赖方。测试夹具与测试类本身不参与生产规则。</p>
 */
@AnalyzeClasses(packages = "com.steadtrack", importOptions = ImportOption.DoNotIncludeTests.class)
class ModuleDependencyTest {

    @ArchTest
    static final ArchRule commonMustNotDependOnBusinessModules = noClasses()
            .that().resideInAPackage("com.steadtrack.common..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.auth..",
                    "com.steadtrack.user..",
                    "com.steadtrack.project..",
                    "com.steadtrack.workitem..",
                    "com.steadtrack.stats..",
                    "com.steadtrack.notification..",
                    "com.steadtrack.apitoken..",
                    "com.steadtrack.ai..",
                    "com.steadtrack.release..",
                    "com.steadtrack.health..",
                    "com.steadtrack.integration..",
                    "com.steadtrack.execution..",
                    "com.steadtrack.provider..")
            .because("common 是最底层，不得反向依赖任何业务或集成模块");

    @ArchTest
    static final ArchRule userMayOnlyDependOnCommon = noClasses()
            .that().resideInAPackage("com.steadtrack.user..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.auth..",
                    "com.steadtrack.project..",
                    "com.steadtrack.workitem..",
                    "com.steadtrack.stats..",
                    "com.steadtrack.notification..",
                    "com.steadtrack.apitoken..",
                    "com.steadtrack.ai..",
                    "com.steadtrack.release..",
                    "com.steadtrack.health..",
                    "com.steadtrack.integration..",
                    "com.steadtrack.execution..",
                    "com.steadtrack.provider..")
            .because("user → common only");

    @ArchTest
    static final ArchRule authMayOnlyDependOnUserAndCommon = noClasses()
            .that().resideInAPackage("com.steadtrack.auth..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.project..",
                    "com.steadtrack.workitem..",
                    "com.steadtrack.stats..",
                    "com.steadtrack.notification..",
                    "com.steadtrack.apitoken..",
                    "com.steadtrack.ai..",
                    "com.steadtrack.release..",
                    "com.steadtrack.health..",
                    "com.steadtrack.integration..",
                    "com.steadtrack.execution..",
                    "com.steadtrack.provider..")
            .because("auth → {user, common}");

    @ArchTest
    static final ArchRule projectMayOnlyDependOnUserAndCommon = noClasses()
            .that().resideInAPackage("com.steadtrack.project..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.auth..",
                    "com.steadtrack.workitem..",
                    "com.steadtrack.stats..",
                    "com.steadtrack.notification..",
                    "com.steadtrack.apitoken..",
                    "com.steadtrack.ai..",
                    "com.steadtrack.release..",
                    "com.steadtrack.health..",
                    "com.steadtrack.integration.core..",
                    "com.steadtrack.provider..")
            .because("project → {user, common}（严禁依赖集成内核或 provider 实现）");

    @ArchTest
    static final ArchRule workItemMayOnlyDependOnProjectUserAndCommon = noClasses()
            .that().resideInAPackage("com.steadtrack.workitem..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.auth..",
                    "com.steadtrack.stats..",
                    "com.steadtrack.notification..",
                    "com.steadtrack.apitoken..",
                    "com.steadtrack.ai..",
                    "com.steadtrack.release..",
                    "com.steadtrack.health..",
                    "com.steadtrack.integration.core..",
                    "com.steadtrack.provider..")
            .because("workitem → {project, user, common, integration.spi, execution}；通知通过 common.event 单向解耦");

    @ArchTest
    static final ArchRule statsMayOnlyDependOnWorkItemProjectUserAndCommon = noClasses()
            .that().resideInAPackage("com.steadtrack.stats..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.auth..",
                    "com.steadtrack.notification..",
                    "com.steadtrack.ai..",
                    "com.steadtrack.release..",
                    "com.steadtrack.health..",
                    "com.steadtrack.integration.core..",
                    "com.steadtrack.provider..")
            .because("stats → {workitem, project, user, common}");

    @ArchTest
    static final ArchRule notificationDependsOnlyOnAllowed = classes()
            .that().resideInAPackage("com.steadtrack.notification..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.notification..",
                    "com.steadtrack.workitem..",
                    "com.steadtrack.project..",
                    "com.steadtrack.user..",
                    "com.steadtrack.common..",
                    "com.steadtrack.integration.spi..",
                    "com.fasterxml..",
                    "java..",
                    "jakarta..",
                    "org.springframework..",
                    "com.baomidou..",
                    "org.apache.ibatis..",
                    "lombok..",
                    "org.slf4j..")
            .because("notification → {workitem, project, user, common, integration.spi} + 框架类型");

    @ArchTest
    static final ArchRule apiTokenDependsOnlyOnUserAndCommon = classes()
            .that().resideInAPackage("com.steadtrack.apitoken..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.apitoken..",
                    "com.steadtrack.user..",
                    "com.steadtrack.common..",
                    "java..",
                    "jakarta..",
                    "org.springframework..",
                    "com.baomidou..",
                    "org.apache.ibatis..",
                    "lombok..",
                    "org.slf4j..")
            .because("apitoken → {user, common} + 框架类型");

    @ArchTest
    static final ArchRule aiDependsOnlyOnAllowed = classes()
            .that().resideInAPackage("com.steadtrack.ai..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.ai..",
                    "com.steadtrack.release..",
                    "com.steadtrack.project..",
                    "com.steadtrack.workitem..",
                    "com.steadtrack.user..",
                    "com.steadtrack.notification..",
                    "com.steadtrack.common..",
                    "com.steadtrack.integration.spi..",
                    "com.steadtrack.execution.port..",
                    "com.steadtrack.execution.model..",
                    "com.fasterxml..",
                    "java..",
                    "jakarta..",
                    "org.springframework..",
                    "com.baomidou..",
                    "org.apache.ibatis..",
                    "lombok..",
                    "org.slf4j..")
            .because("ai → {release, project, workitem, user, notification, common, integration.spi, execution.port/model} + 框架类型");

    @ArchTest
    static final ArchRule releaseDependsOnlyOnAllowed = classes()
            .that().resideInAPackage("com.steadtrack.release..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.release..",
                    "com.steadtrack.project..",
                    "com.steadtrack.workitem..",
                    "com.steadtrack.user..",
                    "com.steadtrack.common..",
                    "com.steadtrack.integration.spi..",
                    "com.steadtrack.execution.port..",
                    "com.steadtrack.execution.model..",
                    "com.fasterxml..",
                    "java..",
                    "jakarta..",
                    "org.springframework..",
                    "com.baomidou..",
                    "org.apache.ibatis..",
                    "lombok..",
                    "org.slf4j..")
            .because("release → {project, workitem, user, common, integration.spi, execution.port/model} + 框架类型，禁止依赖 ai 与 provider");

    // ------------------------------------------------------------------
    // 六边形插件化集成架构守卫（Phase 0 新增）
    // ------------------------------------------------------------------

    @ArchTest
    static final ArchRule spiMustBePureJavaAndFrameworkFree = classes()
            .that().resideInAPackage("com.steadtrack.integration.spi..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.integration.spi..",
                    "java..")
            .because("steadtrack-integration-spi 必须保持纯 Java 21 零框架依赖，保障 PF4J 插件 ABI 稳定");

    @ArchTest
    static final ArchRule integrationCoreMustNotDependOnBusinessModules = noClasses()
            .that().resideInAPackage("com.steadtrack.integration.core..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.auth..",
                    "com.steadtrack.user..",
                    "com.steadtrack.project..",
                    "com.steadtrack.workitem..",
                    "com.steadtrack.stats..",
                    "com.steadtrack.notification..",
                    "com.steadtrack.apitoken..",
                    "com.steadtrack.ai..",
                    "com.steadtrack.release..",
                    "com.steadtrack.health..",
                    "com.steadtrack.execution..",
                    "com.steadtrack.provider..")
            .because("集成治理内核（Shared Kernel）严禁依赖业务领域、异步执行层或具体 provider 实现");

    @ArchTest
    static final ArchRule executionMustNotDependOnProviders = noClasses()
            .that().resideInAPackage("com.steadtrack.execution..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.provider..",
                    "com.steadtrack.auth..",
                    "com.steadtrack.user..",
                    "com.steadtrack.project..",
                    "com.steadtrack.workitem..",
                    "com.steadtrack.stats..",
                    "com.steadtrack.notification..",
                    "com.steadtrack.apitoken..",
                    "com.steadtrack.ai..",
                    "com.steadtrack.release..",
                    "com.steadtrack.health..")
            .because("steadtrack-execution 仅通过 SPI 与注册中心调度插件，严禁依赖具体 provider 或业务模块");

    @ArchTest
    static final ArchRule platformMustNotDependOnProviders = noClasses()
            .that().resideInAnyPackage(
                    "com.steadtrack.auth..",
                    "com.steadtrack.user..",
                    "com.steadtrack.project..",
                    "com.steadtrack.workitem..",
                    "com.steadtrack.stats..",
                    "com.steadtrack.notification..",
                    "com.steadtrack.apitoken..",
                    "com.steadtrack.ai..",
                    "com.steadtrack.release..",
                    "com.steadtrack.health..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.provider..",
                    "com.steadtrack.integration.core..")
            .because("平台核心层只认语义端口与执行门面，严禁依赖具体 provider 或集成治理实现包");

    @ArchTest
    static final ArchRule platformUsesOnlyFacadesAndApprovedLibraries = classes()
            .that().resideInAnyPackage(
                    "com.steadtrack.auth..",
                    "com.steadtrack.user..",
                    "com.steadtrack.project..",
                    "com.steadtrack.workitem..",
                    "com.steadtrack.stats..",
                    "com.steadtrack.notification..",
                    "com.steadtrack.apitoken..",
                    "com.steadtrack.ai..",
                    "com.steadtrack.release..",
                    "com.steadtrack.health..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.ai..", "com.steadtrack.apitoken..", "com.steadtrack.auth..", "com.steadtrack.health..",
                    "com.steadtrack.notification..", "com.steadtrack.project..", "com.steadtrack.release..",
                    "com.steadtrack.stats..", "com.steadtrack.user..", "com.steadtrack.workitem..", "com.steadtrack.common..",
                    "com.steadtrack.integration.spi..", "com.steadtrack.execution.port..", "com.steadtrack.execution.model..",
                    "java..", "javax.sql..", "jakarta..", "org.springframework..", "org.springdoc..",
                    "org.apache.ibatis..", "com.baomidou..", "com.fasterxml..", "lombok..", "org.slf4j..",
                    "io.micrometer..", "io.jsonwebtoken..", "io.swagger..")
            .because("平台层只使用执行门面、SPI 和基础库，禁止直接引入厂商 SDK");

    @ArchTest
    static final ArchRule providersUseOnlySpiAndJdk = classes()
            .that().resideInAPackage("com.steadtrack.provider..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(
                    "java..", "com.steadtrack.provider..", "com.steadtrack.integration.spi..");

    @ArchTest
    static final ArchRule providersMustNotDependOnSpring = noClasses()
            .that().resideInAPackage("com.steadtrack.provider..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "org.springframework..",
                    "com.steadtrack.integration.core..",
                    "com.steadtrack.execution..",
                    "com.steadtrack.auth..",
                    "com.steadtrack.user..",
                    "com.steadtrack.project..",
                    "com.steadtrack.workitem..",
                    "com.steadtrack.stats..",
                    "com.steadtrack.notification..",
                    "com.steadtrack.apitoken..",
                    "com.steadtrack.ai..",
                    "com.steadtrack.release..",
                    "com.steadtrack.health..")
            .allowEmptyShould(true)
            .because("外部 PF4J provider 插件严禁依赖 Spring Root 容器、治理层实现或业务模块");

    @ArchTest
    static final ArchRule providersMustNotBypassGovernedHttp = noClasses()
            .that().resideInAPackage("com.steadtrack.provider..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "java.net.http..",
                    "org.springframework.web.client..",
                    "org.springframework.web.reactive.function.client..",
                    "okhttp3..")
            .allowEmptyShould(true)
            .because("provider 插件必须通过 PluginHostContext.httpExecutor() 发起出站 HTTP 请求");
}
