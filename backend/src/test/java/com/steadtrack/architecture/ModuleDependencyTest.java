package com.steadtrack.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/**
 * 模块依赖矩阵（架构设计 §4.1，M3 增补通知模块）。
 *
 * <p>行 = 依赖方，列 = 被依赖方。测试夹具与测试类本身不参与生产规则。</p>
 *
 * <p>注意：黑名单规则必须逐个列出新模块，否则新模块被旧模块反向依赖不会被发现
 * （设计 §4.2 明确指出这一点）。{@code notification} 自身用白名单规则约束。</p>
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
                    "com.steadtrack.health..")
            .because("common 是最底层，不得反向依赖任何业务模块");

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
                    "com.steadtrack.health..")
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
                    "com.steadtrack.health..")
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
                    "com.steadtrack.health..")
            .because("project → {user, common}");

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
                    "com.steadtrack.health..")
            .because("workitem → {project, user, common}；通知通过 common.event 单向解耦");

    @ArchTest
    static final ArchRule statsMayOnlyDependOnWorkItemProjectUserAndCommon = noClasses()
            .that().resideInAPackage("com.steadtrack.stats..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.auth..",
                    "com.steadtrack.notification..",
                    "com.steadtrack.ai..",
                    "com.steadtrack.release..",
                    "com.steadtrack.health..")
            .because("stats → {workitem, project, user, common}");

    /**
     * 白名单：notification 只能依赖 {workitem, project, user, common} 与框架。
     *
     * <p>比黑名单更严格，同时防止未来误引入第三方库。设计清单之外有两处必要增补：</p>
     * <ul>
     *   <li>{@code com.fasterxml..}：{@code UserPreferencePort.getExtra} 返回
     *       {@code JsonNode}，偏好读取无法绕开；</li>
     *   <li>{@code org.apache.ibatis..}：Mapper 的 {@code @Select}/{@code @Param}
     *       等注解来自 MyBatis（设计清单只写了 {@code com.baomidou..}，
     *       漏了底层包，与其他模块的实际依赖一致）。</li>
     * </ul>
     */
    @ArchTest
    static final ArchRule notificationDependsOnlyOnAllowed = classes()
            .that().resideInAPackage("com.steadtrack.notification..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.notification..",
                    "com.steadtrack.workitem..",
                    "com.steadtrack.project..",
                    "com.steadtrack.user..",
                    "com.steadtrack.common..",
                    "com.fasterxml..",
                    "java..",
                    "jakarta..",
                    "org.springframework..",
                    "com.baomidou..",
                    "org.apache.ibatis..",
                    "lombok..",
                    "org.slf4j..")
            .because("notification → {workitem, project, user, common} + 框架类型");

    /**
     * 白名单：apitoken 只能依赖 {user, common} 与框架。
     *
     * <p>认证过滤器在 common 层，通过 {@code ApiTokenAuthenticationPort} 调用本模块，
     * 因此本模块不得反向依赖 auth / project / workitem / stats / notification。</p>
     */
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

    /**
     * 白名单：ai 只能依赖 {project, workitem, user, notification, common} 与框架。
     *
     * <p>AI 自动化需要读取项目/状态/工作项、写评论与事件、发送站内通知，并直接使用
     * Spring JDBC 访问 PostgreSQL 队列（JSONB / FOR UPDATE SKIP LOCKED）与安全过滤器。</p>
     */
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
                    "com.fasterxml..",
                    "java..",
                    "jakarta..",
                    "org.springframework..",
                    "com.baomidou..",
                    "org.apache.ibatis..",
                    "lombok..",
                    "org.slf4j..")
            .because("ai → {release, project, workitem, user, notification, common} + 框架类型");

    /**
     * 白名单：release 只能依赖 {project, workitem, user, common} 与框架，
     * 严禁反向依赖 {@code com.steadtrack.ai..}（由 AI 模块通过 SPI 接入发布内核）。
     */
    @ArchTest
    static final ArchRule releaseDependsOnlyOnAllowed = classes()
            .that().resideInAPackage("com.steadtrack.release..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(
                    "com.steadtrack.release..",
                    "com.steadtrack.project..",
                    "com.steadtrack.workitem..",
                    "com.steadtrack.user..",
                    "com.steadtrack.common..",
                    "com.fasterxml..",
                    "java..",
                    "jakarta..",
                    "org.springframework..",
                    "com.baomidou..",
                    "org.apache.ibatis..",
                    "lombok..",
                    "org.slf4j..")
            .because("release → {project, workitem, user, common} + 框架类型，禁止依赖 ai");
}
