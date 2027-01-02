package com.steadtrack.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.util.TraceIds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * 容器级 /error 信封（D-04）：Security 防火墙拒绝的请求也必须走统一响应体。
 */
class ApiErrorControllerTest {

    private final ApiErrorController controller = new ApiErrorController();

    @BeforeEach
    void setUp() {
        MDC.put(TraceIds.MDC_KEY, "trace-error");
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void mapsClientErrorStatusToEnvelope() {
        ResponseEntity<ApiResponse<Object>> response = controller.error(request(400));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().code()).isEqualTo(1001);
        assertThat(response.getBody().traceId()).isEqualTo("trace-error");
    }

    @Test
    void mapsNotFoundAndMethodNotAllowed() {
        assertThat(controller.error(request(404)).getBody().code()).isEqualTo(1003);
        assertThat(controller.error(request(405)).getBody().code()).isEqualTo(1004);
        assertThat(controller.error(request(415)).getBody().code()).isEqualTo(1006);
    }

    @Test
    void mapsServerErrorToSystemError() {
        ResponseEntity<ApiResponse<Object>> response = controller.error(request(500));

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody().code()).isEqualTo(1000);
    }

    @Test
    void missingStatusAttributeFallsBackTo500() {
        ResponseEntity<ApiResponse<Object>> response = controller.error(new MockHttpServletRequest());

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody().code()).isEqualTo(1000);
    }

    private static MockHttpServletRequest request(int status) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(jakarta.servlet.RequestDispatcher.ERROR_STATUS_CODE, status);
        return request;
    }
}
