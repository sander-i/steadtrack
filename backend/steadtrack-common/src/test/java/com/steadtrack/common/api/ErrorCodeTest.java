package com.steadtrack.common.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ErrorCodeTest {

    @Test
    void codesAreUnique() {
        Set<Integer> codes = new HashSet<>();
        for (ErrorCode value : ErrorCode.values()) {
            assertThat(codes.add(value.code()))
                    .as("duplicate error code %s", value.code())
                    .isTrue();
        }
    }

    @Test
    void everyCodeIsZeroOrFourToFiveDigits() {
        for (ErrorCode value : ErrorCode.values()) {
            if (value == ErrorCode.SUCCESS) {
                assertThat(value.code()).isZero();
            } else {
                assertThat(value.code()).isBetween(1000, 11999);
            }
        }
    }

    @Test
    void messagesAndHttpStatusesArePresent() {
        for (ErrorCode value : ErrorCode.values()) {
            assertThat(value.message()).isNotBlank();
            assertThat(value.httpStatus()).isBetween(200, 599);
        }
    }

    @Test
    void documentedHttpStatusMappings() {
        assertThat(ErrorCode.ACCOUNT_LOCKED.httpStatus()).isEqualTo(423);
        assertThat(ErrorCode.FORBIDDEN.httpStatus()).isEqualTo(403);
        assertThat(ErrorCode.PROJECT_KEY_DUPLICATE.httpStatus()).isEqualTo(409);
        assertThat(ErrorCode.VERSION_CONFLICT.httpStatus()).isEqualTo(409);
        assertThat(ErrorCode.IF_MATCH_REQUIRED.httpStatus()).isEqualTo(428);
        assertThat(ErrorCode.BATCH_PARTIAL_FAILURE.httpStatus()).isEqualTo(200);
        assertThat(ErrorCode.STATS_REBUILD_RUNNING.httpStatus()).isEqualTo(409);
    }

    @Test
    void fromCodeFindsKnownAndRejectsUnknown() {
        assertThat(ErrorCode.fromCode(2004)).contains(ErrorCode.ACCESS_TOKEN_MISSING);
        assertThat(ErrorCode.fromCode(9999)).isEmpty();
    }

    @Test
    void successFlag() {
        assertThat(ErrorCode.SUCCESS.isSuccess()).isTrue();
        assertThat(ErrorCode.SYSTEM_ERROR.isSuccess()).isFalse();
    }

    @Test
    void coversAllAssignedCodeSegments() {
        // 1xxx..6xxx 每段至少有一个码；M3 起 6xxx 为通知段。
        assertThat(Arrays.stream(ErrorCode.values()).anyMatch(e -> e.code() / 1000 == 1)).isTrue();
        assertThat(Arrays.stream(ErrorCode.values()).anyMatch(e -> e.code() / 1000 == 2)).isTrue();
        assertThat(Arrays.stream(ErrorCode.values()).anyMatch(e -> e.code() / 1000 == 3)).isTrue();
        assertThat(Arrays.stream(ErrorCode.values()).anyMatch(e -> e.code() / 1000 == 4)).isTrue();
        assertThat(Arrays.stream(ErrorCode.values()).anyMatch(e -> e.code() / 1000 == 5)).isTrue();
        assertThat(Arrays.stream(ErrorCode.values()).anyMatch(e -> e.code() / 1000 == 6)).isTrue();
    }

    @Test
    void notificationCodesAreDocumented() {
        assertThat(ErrorCode.NOTIFICATION_NOT_FOUND.code()).isEqualTo(6001);
        assertThat(ErrorCode.NOTIFICATION_NOT_FOUND.httpStatus()).isEqualTo(404);
        assertThat(ErrorCode.NOTIFICATION_NOT_OWNER.httpStatus()).isEqualTo(403);
        assertThat(ErrorCode.NOTIFICATION_TYPE_INVALID.httpStatus()).isEqualTo(400);
    }

    @Test
    void iterationCodesAreDocumented() {
        // M3-2 迭代/里程碑：3014/3015/3016 冲突，3017 归属不匹配。
        assertThat(ErrorCode.ITERATION_NAME_DUPLICATE.code()).isEqualTo(3014);
        assertThat(ErrorCode.ITERATION_NAME_DUPLICATE.httpStatus()).isEqualTo(409);
        assertThat(ErrorCode.ITERATION_ACTIVE_CONFLICT.code()).isEqualTo(3015);
        assertThat(ErrorCode.ITERATION_ACTIVE_CONFLICT.httpStatus()).isEqualTo(409);
        assertThat(ErrorCode.ITERATION_IN_USE.code()).isEqualTo(3016);
        assertThat(ErrorCode.ITERATION_IN_USE.httpStatus()).isEqualTo(409);
        assertThat(ErrorCode.ITERATION_PROJECT_MISMATCH.code()).isEqualTo(3017);
        assertThat(ErrorCode.ITERATION_PROJECT_MISMATCH.httpStatus()).isEqualTo(400);
    }

    @Test
    void integrationAndExecutionCodesAreDocumented() {
        assertThat(ErrorCode.INTEGRATION_CONNECTION_NOT_FOUND.code()).isEqualTo(10001);
        assertThat(ErrorCode.INTEGRATION_CONNECTION_NOT_FOUND.httpStatus()).isEqualTo(404);
        assertThat(ErrorCode.CREDENTIAL_DECRYPT_FAILED.code()).isEqualTo(10003);
        assertThat(ErrorCode.CREDENTIAL_DECRYPT_FAILED.httpStatus()).isEqualTo(500);
        assertThat(ErrorCode.WEBHOOK_SIGNATURE_INVALID.code()).isEqualTo(10008);
        assertThat(ErrorCode.WEBHOOK_SIGNATURE_INVALID.httpStatus()).isEqualTo(401);
        assertThat(ErrorCode.CICD_TRIGGER_DENIED.code()).isEqualTo(10012);
        assertThat(ErrorCode.CICD_TRIGGER_DENIED.httpStatus()).isEqualTo(403);
        assertThat(ErrorCode.EXECUTION_TASK_NOT_FOUND.code()).isEqualTo(11001);
        assertThat(ErrorCode.EXECUTION_LOG_LIMIT_EXCEEDED.code()).isEqualTo(11004);
    }
}