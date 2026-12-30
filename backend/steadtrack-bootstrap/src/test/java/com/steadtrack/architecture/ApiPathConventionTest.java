package com.steadtrack.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * 接口路径规范守护（STEADTRACK-22）。
 *
 * <p>基准：业务接口统一前缀 {@code /api/v1}；按服务/资源分层；资源名用复数；
 * 动作用 HTTP 方法表达，禁止 {@code /getXxx}、{@code /doXxx} 等动词路径。
 * 基础设施端点（{@code /error}、{@code /actuator}、{@code /healthz}、
 * OpenAPI 文档）不在本测试扫描范围内。完整盘点与豁免清单见
 * {@code docs/2026-12-24-SteadTrack-接口路径盘点与统一规范.md}。</p>
 */
class ApiPathConventionTest {

    private static final String API_PREFIX = "/api/v1/";

    /** 基础设施控制器，路径由框架/网关约定，不纳入业务路径基线。 */
    private static final Set<String> INFRA_CONTROLLERS = Set.of(
            "com.steadtrack.common.web.ApiErrorController");

    /** 顶层资源名（复数）。 */
    private static final Set<String> PLURAL_RESOURCE_ROOTS = Set.of(
            "projects", "work-items", "worklogs", "comments", "users",
            "notifications", "api-tokens", "ai-jobs", "ai-merge-sets", "integrations");

    /** 经评审豁免的顶层命名空间，新增豁免须先更新接口路径规范文档。 */
    private static final Set<String> EXEMPT_ROOTS = Set.of(
            "auth", "me", "search", "stats", "admin", "ai", "ai-config", "release", "steadtrack");

    @Test
    void allBusinessEndpointsUseApiV1Prefix() {
        List<String> violations = new ArrayList<>();
        for (Endpoint endpoint : endpoints()) {
            if (!endpoint.path().startsWith(API_PREFIX)) {
                violations.add(endpoint + "（缺少 /api/v1 前缀）");
            }
        }
        assertThat(violations)
                .as("业务接口必须统一使用 /api/v1 前缀")
                .isEmpty();
    }

    @Test
    void noVerbStylePathSegments() {
        List<String> violations = new ArrayList<>();
        for (Endpoint endpoint : endpoints()) {
            for (String segment : endpoint.path().split("/")) {
                if (segment.isEmpty() || segment.startsWith("{")) {
                    continue;
                }
                if (segment.matches("^(get|do)([A-Z0-9_]|$|-)")
                        || segment.matches("(?i)^(get|do)-.*")) {
                    violations.add(endpoint + "（动词路径段：" + segment + "）");
                }
            }
        }
        assertThat(violations)
                .as("不得使用 /getXxx、/doXxx 等动词路径")
                .isEmpty();
    }

    @Test
    void topLevelResourcesArePluralOrExempt() {
        List<String> violations = new ArrayList<>();
        for (Endpoint endpoint : endpoints()) {
            if (!endpoint.path().startsWith(API_PREFIX)) {
                continue;
            }
            String root = endpoint.path().substring(API_PREFIX.length()).split("/")[0];
            if (!PLURAL_RESOURCE_ROOTS.contains(root) && !EXEMPT_ROOTS.contains(root)) {
                violations.add(endpoint + "（顶层资源：" + root + "）");
            }
        }
        assertThat(violations)
                .as("顶层资源名须为复数；新增单数或特殊命名空间须先在规范文档登记豁免")
                .isEmpty();
    }

    private static List<Endpoint> endpoints() {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));

        List<Endpoint> result = new ArrayList<>();
        for (BeanDefinition definition : scanner.findCandidateComponents("com.steadtrack")) {
            Class<?> controller = loadClass(definition.getBeanClassName());
            if (INFRA_CONTROLLERS.contains(controller.getName()) || isTestClass(controller)) {
                continue;
            }
            RequestMapping classMapping =
                    AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
            List<String> classPaths = paths(classMapping);
            if (classPaths.isEmpty()) {
                classPaths = List.of("");
            }
            for (Method method : controller.getDeclaredMethods()) {
                RequestMapping mapping =
                        AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (mapping == null) {
                    continue;
                }
                String httpMethod = Arrays.stream(mapping.method())
                        .map(RequestMethod::name)
                        .findFirst()
                        .orElse("ANY");
                List<String> methodPaths = paths(mapping);
                if (methodPaths.isEmpty()) {
                    methodPaths = List.of("");
                }
                for (String classPath : classPaths) {
                    for (String methodPath : methodPaths) {
                        result.add(new Endpoint(httpMethod, combine(classPath, methodPath),
                                controller.getSimpleName() + "#" + method.getName()));
                    }
                }
            }
        }
        result.sort(Comparator.comparing(Endpoint::path)
                .thenComparing(Endpoint::httpMethod)
                .thenComparing(Endpoint::handler));
        return result;
    }

    private static List<String> paths(RequestMapping mapping) {
        if (mapping == null) {
            return List.of();
        }
        if (mapping.path().length > 0) {
            return List.of(mapping.path());
        }
        return List.of(mapping.value());
    }

    private static String combine(String classPath, String methodPath) {
        if (classPath.isEmpty()) {
            return methodPath.isEmpty() ? "/" : normalize(methodPath);
        }
        if (methodPath.isEmpty()) {
            return normalize(classPath);
        }
        String joined = classPath.endsWith("/") || methodPath.startsWith("/")
                ? classPath + methodPath
                : classPath + "/" + methodPath;
        return normalize(joined);
    }

    private static String normalize(String path) {
        return path.replaceAll("/{2,}", "/");
    }

    private static Class<?> loadClass(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException ex) {
            throw new IllegalStateException("无法加载控制器类：" + className, ex);
        }
    }

    /** 组件扫描同时覆盖 target/classes 与 target/test-classes，测试夹具控制器须排除。 */
    private static boolean isTestClass(Class<?> controller) {
        var source = controller.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) {
            return false;
        }
        String location = source.getLocation().toString().replace('\\', '/');
        return location.contains("/test-classes/");
    }

    private record Endpoint(String httpMethod, String path, String handler) {
        @Override
        public String toString() {
            return httpMethod + " " + path + " [" + handler + "]";
        }
    }
}
