package com.steadtrack.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.steadtrack.common.api.ErrorCode;
import org.junit.jupiter.api.Test;

/**
 * {@link Etag} 解析单测：合法、带引号、弱校验、负数、垃圾值、缺失。
 */
class EtagTest {

    @Test
    void parsesPlainQuotedAndWeakValues() {
        assertThat(Etag.parse("3")).isEqualTo(3L);
        assertThat(Etag.parse(" 3 ")).isEqualTo(3L);
        assertThat(Etag.parse("\"3\"")).isEqualTo(3L);
        assertThat(Etag.parse("W/\"3\"")).isEqualTo(3L);
        assertThat(Etag.parse("W/3")).isEqualTo(3L);
        assertThat(Etag.parse("\"0\"")).isZero();
    }

    @Test
    void rejectsNegativeVersion() {
        BadRequestException ex = catchThrowableOfType(() -> Etag.parse("-3"),
                BadRequestException.class);
        assertThat(ex).isNotNull();
        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.IF_MATCH_INVALID);
        assertThat(ex.getErrorCode().httpStatus()).isEqualTo(400);
    }

    @Test
    void rejectsGarbageValues() {
        for (String garbage : new String[] {"abc", "\"3", "3\"", "W/", "\"\"", "1.5"}) {
            BadRequestException ex = catchThrowableOfType(() -> Etag.parse(garbage),
                    BadRequestException.class);
            assertThat(ex).as("garbage: %s", garbage).isNotNull();
            assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.IF_MATCH_INVALID);
        }
    }

    @Test
    void reportsMissingHeaderAs428() {
        for (String missing : new String[] {null, "", "   "}) {
            BadRequestException ex = catchThrowableOfType(() -> Etag.parse(missing),
                    BadRequestException.class);
            assertThat(ex).as("missing: '%s'", missing).isNotNull();
            assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.IF_MATCH_REQUIRED);
            assertThat(ex.getErrorCode().httpStatus()).isEqualTo(428);
        }
    }

    @Test
    void formatsWithQuotes() {
        assertThat(Etag.format(0)).isEqualTo("\"0\"");
        assertThat(Etag.format(42)).isEqualTo("\"42\"");
    }
}