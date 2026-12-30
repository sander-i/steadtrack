package com.steadtrack.common.util;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class TraceIdsTest {

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void currentReadsMdc() {
        MDC.put(TraceIds.MDC_KEY, "abc-123");
        assertThat(TraceIds.current()).isEqualTo("abc-123");
    }

    @Test
    void validIdsArePreserved() {
        assertThat(TraceIds.resolve("abc-123")).isEqualTo("abc-123");
        assertThat(TraceIds.resolve("A".repeat(64))).hasSize(64);
    }

    @Test
    void invalidIdsBecomeUuid() {
        assertThat(UUID.fromString(TraceIds.resolve(null))).isNotNull();
        assertThat(UUID.fromString(TraceIds.resolve(""))).isNotNull();
        assertThat(UUID.fromString(TraceIds.resolve("A".repeat(65)))).isNotNull();
        assertThat(UUID.fromString(TraceIds.resolve("bad_id"))).isNotNull();
        assertThat(UUID.fromString(TraceIds.resolve("bad id"))).isNotNull();
        assertThat(UUID.fromString(TraceIds.resolve("中文"))).isNotNull();
    }
}