package com.steadtrack.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.metrics.SteadTrackMetrics;
import com.steadtrack.common.util.TraceIds;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

class GlobalExceptionHandlerTest {

    private MockMvc mockMvc;
    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        MDC.put(TraceIds.MDC_KEY, "trace-test");
        meterRegistry = new SimpleMeterRegistry();
        mockMvc = MockMvcBuilders.standaloneSetup(new ThrowingController())
                .setControllerAdvice(new GlobalExceptionHandler(new SteadTrackMetrics(meterRegistry)))
                .build();
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void businessExceptionKeepsCodeMessageAndPayload() throws Exception {
        mockMvc.perform(get("/test/business"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(3002))
                .andExpect(jsonPath("$.message").value("key 重复"))
                .andExpect(jsonPath("$.data.key").value("PAY"))
                .andExpect(jsonPath("$.traceId").value("trace-test"));
        // P6：409 在统一异常处理内计数，tag 为业务码。
        assertThat(meterRegistry.get(SteadTrackMetrics.HTTP_CONFLICT)
                .tag("code", "3002").counter().count()).isEqualTo(1.0);
    }

    @Test
    void notFoundExceptionMapsTo1003() throws Exception {
        mockMvc.perform(get("/test/not-found"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(1003))
                .andExpect(jsonPath("$.message").value("missing"))
                .andExpect(jsonPath("$.traceId").value("trace-test"));
    }

    @Test
    void conflictExceptionCarriesCurrentVersion() throws Exception {
        mockMvc.perform(get("/test/conflict"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(4003))
                .andExpect(jsonPath("$.data.currentVersion").value(7));
    }

    @Test
    void forbiddenAndLockedAndBadRequestMapToTheirCodes() throws Exception {
        mockMvc.perform(get("/test/forbidden"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(2009));

        mockMvc.perform(get("/test/locked"))
                .andExpect(status().is(423))
                .andExpect(jsonPath("$.code").value(2003));

        mockMvc.perform(get("/test/bad-request"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(3004));
    }

    @Test
    void beanValidationReturns1001WithFieldDetail() throws Exception {
        mockMvc.perform(post("/test/valid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1001))
                .andExpect(jsonPath("$.message").value("参数校验失败"))
                .andExpect(jsonPath("$.data.name").value("name 不能为空"));
    }

    @Test
    void unreadableBodyReturns1002() throws Exception {
        mockMvc.perform(post("/test/body")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1002))
                .andExpect(jsonPath("$.traceId").value("trace-test"));
    }

    @Test
    void accessDeniedReturns2009() throws Exception {
        mockMvc.perform(get("/test/denied"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(2009))
                .andExpect(jsonPath("$.message").value("无权限"));
    }

    @Test
    void noResourceReturns1003() throws Exception {
        mockMvc.perform(get("/test/no-resource"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(1003));
    }

    @Test
    void unsupportedMethodReturns1004() throws Exception {
        mockMvc.perform(get("/test/only-post"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value(1004));
    }

    @Test
    void unknownExceptionReturns1000() throws Exception {
        mockMvc.perform(get("/test/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(1000))
                .andExpect(jsonPath("$.message").value("系统内部错误"))
                .andExpect(jsonPath("$.traceId").value("trace-test"));
    }

    @Test
    void typeMismatchReturns1001Not500() throws Exception {
        mockMvc.perform(get("/test/number").param("page", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1001))
                .andExpect(jsonPath("$.message").value("参数 page 类型不匹配"))
                .andExpect(jsonPath("$.data.page").value("类型不匹配"))
                .andExpect(jsonPath("$.traceId").value("trace-test"));
    }

    @Test
    void pathVariableTypeMismatchReturns1001Not500() throws Exception {
        mockMvc.perform(get("/test/number/abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1001))
                .andExpect(jsonPath("$.message").value("参数 id 类型不匹配"));
    }

    @Test
    void missingRequiredParameterReturns1001() throws Exception {
        mockMvc.perform(get("/test/required"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1001))
                .andExpect(jsonPath("$.message").value("缺少必填参数 key"))
                .andExpect(jsonPath("$.data.key").value("必填参数缺失"));
    }

    @Test
    void unsupportedMediaTypeReturns1006() throws Exception {
        mockMvc.perform(post("/test/body")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("{}"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value(1006))
                .andExpect(jsonPath("$.message").value("不支持的内容类型"));
    }

    @Test
    void asyncRequestTimeoutIsRethrownNotSwallowed() {
        GlobalExceptionHandler handler =
                new GlobalExceptionHandler(new SteadTrackMetrics(meterRegistry));
        AsyncRequestTimeoutException exception = new AsyncRequestTimeoutException();

        assertThatThrownBy(() -> handler.handleAsyncRequestTimeout(exception))
                .isSameAs(exception);
    }

    @Test
    void businessExceptionAccessors() {
        BusinessException exception =
                new BusinessException(ErrorCode.PROJECT_KEY_DUPLICATE, "dup", Map.of("key", "PAY"));

        assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.PROJECT_KEY_DUPLICATE);
        assertThat(exception.getMessage()).isEqualTo("dup");
        assertThat(exception.getPayload()).isEqualTo(Map.of("key", "PAY"));
        assertThat(new BusinessException(ErrorCode.SYSTEM_ERROR).getMessage()).isEqualTo("系统内部错误");
    }

    @Test
    void exceptionDefaultConstructorsUseTheirDefaultCodes() {
        ConflictException defaultConflict = new ConflictException("conflict");
        ConflictException codedConflict = new ConflictException(ErrorCode.VERSION_CONFLICT, "v");
        BadRequestException defaultBadRequest = new BadRequestException("bad");

        assertThat(defaultConflict.getErrorCode()).isEqualTo(ErrorCode.CONCURRENT_MODIFICATION);
        assertThat(codedConflict.getErrorCode()).isEqualTo(ErrorCode.VERSION_CONFLICT);
        assertThat(defaultBadRequest.getErrorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @RestController
    static class ThrowingController {

        @GetMapping("/test/business")
        void business() {
            throw new BusinessException(ErrorCode.PROJECT_KEY_DUPLICATE, "key 重复",
                    Map.of("key", "PAY"));
        }

        @GetMapping("/test/not-found")
        void notFound() {
            throw new NotFoundException("missing");
        }

        @GetMapping("/test/conflict")
        void conflict() {
            throw new ConflictException(ErrorCode.VERSION_CONFLICT, "version conflict",
                    Map.of("currentVersion", 7));
        }

        @GetMapping("/test/forbidden")
        void forbidden() {
            throw new ForbiddenException("forbidden");
        }

        @GetMapping("/test/locked")
        void locked() {
            throw new LockedException("locked");
        }

        @GetMapping("/test/bad-request")
        void badRequest() {
            throw new BadRequestException(ErrorCode.PROJECT_KEY_INVALID, "bad key");
        }

        @PostMapping("/test/valid")
        void valid(@Valid @RequestBody ValidationPayload payload) {
            // no-op
        }

        @PostMapping("/test/body")
        void body(@RequestBody ValidationPayload payload) {
            // no-op
        }

        @GetMapping("/test/denied")
        void denied() {
            throw new AccessDeniedException("denied");
        }

        @GetMapping("/test/no-resource")
        void noResource() throws NoResourceFoundException {
            throw new NoResourceFoundException(HttpMethod.GET, "/missing");
        }

        @PostMapping("/test/only-post")
        void onlyPost() {
            // no-op
        }

        @GetMapping("/test/boom")
        void boom() {
            throw new IllegalStateException("boom");
        }

        @GetMapping("/test/number")
        void number(@RequestParam int page) {
            // no-op
        }

        @GetMapping("/test/number/{id}")
        void numberPath(@PathVariable long id) {
            // no-op
        }

        @GetMapping("/test/required")
        void required(@RequestParam String key) {
            // no-op
        }
    }

    record ValidationPayload(@NotBlank(message = "name 不能为空") String name) {
    }
}