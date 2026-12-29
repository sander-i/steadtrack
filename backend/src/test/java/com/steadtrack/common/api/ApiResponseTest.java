package com.steadtrack.common.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.common.util.TraceIds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class ApiResponseTest {

    @BeforeEach
    void setUp() {
        MDC.put(TraceIds.MDC_KEY, "trace-api");
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void okCarriesDataAndTraceId() {
        ApiResponse<String> response = ApiResponse.ok("payload");

        assertThat(response.code()).isZero();
        assertThat(response.message()).isEqualTo("ok");
        assertThat(response.data()).isEqualTo("payload");
        assertThat(response.traceId()).isEqualTo("trace-api");
    }

    @Test
    void okWithoutData() {
        ApiResponse<Void> response = ApiResponse.ok();

        assertThat(response.code()).isZero();
        assertThat(response.data()).isNull();
        assertThat(response.traceId()).isEqualTo("trace-api");
    }

    @Test
    void errorUsesDefaultMessage() {
        ApiResponse<Void> response = ApiResponse.error(ErrorCode.PROJECT_NOT_FOUND);

        assertThat(response.code()).isEqualTo(3001);
        assertThat(response.message()).isEqualTo("项目不存在");
        assertThat(response.data()).isNull();
        assertThat(response.traceId()).isEqualTo("trace-api");
    }

    @Test
    void errorAllowsCustomMessage() {
        ApiResponse<Void> response = ApiResponse.error(ErrorCode.SYSTEM_ERROR, "boom");

        assertThat(response.code()).isEqualTo(1000);
        assertThat(response.message()).isEqualTo("boom");
    }
}