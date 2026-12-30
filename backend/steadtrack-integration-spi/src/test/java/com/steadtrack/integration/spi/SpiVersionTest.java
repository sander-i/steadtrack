package com.steadtrack.integration.spi;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SpiVersion} 单元测试。
 */
class SpiVersionTest {

    @Test
    void currentVersionShouldBeCompatibleWithExactAndSelfCaret() {
        assertThat(SpiVersion.CURRENT).isEqualTo("1.0.0");
        assertThat(SpiVersion.isCompatible("1.0.0")).isTrue();
        assertThat(SpiVersion.isCompatible("=1.0.0")).isTrue();
        assertThat(SpiVersion.isCompatible("^1.0.0")).isTrue();
        assertThat(SpiVersion.isCompatible("1.0.1")).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
            "1.0.0, 1.0.0, true",
            "1.2.3, 1.2.3, true",
            "1.2.3, 1.2.4, false",
            "1.2.3, =1.2.3, true",
            "1.5.0, >=1.0.0 <2.0.0, true",
            "2.0.0, >=1.0.0 <2.0.0, false",
            "0.9.9, >=1.0.0 <2.0.0, false",
            "1.2.0, '>=1.0.0, <=1.2.0', true",
            "1.2.1, '>=1.0.0, <=1.2.0', false",
            "1.0.1, >1.0.0, true",
            "1.0.0, >1.0.0, false",
            "1.2.0, <=1.2.0, true",
            "1.1.9, <=1.2.0, true",
            "1.2.1, <=1.2.0, false",
            "1.0.0, ^1.0.0, true",
            "1.9.9, ^1.0.0, true",
            "2.0.0, ^1.0.0, false",
            "0.9.9, ^1.0.0, false",
            "0.2.3, ^0.2.3, true",
            "0.2.9, ^0.2.3, true",
            "0.3.0, ^0.2.3, false",
            "0.2.2, ^0.2.3, false",
            "0.0.3, ^0.0.3, true",
            "0.0.4, ^0.0.3, false",
            "1.0.0, *, true",
            "99.88.77, *, true"
    })
    void shouldEvaluateSemVerRangesCorrectly(String current, String range, boolean expected) {
        assertThat(SpiVersion.isCompatible(current, range)).isEqualTo(expected);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", ",", "invalid", "1.0", ">=1.0", ">= 1.0.0", "==1.0.0", "* 1.0.0", "1.0.0-alpha", "01.0.0"})
    void shouldRejectBlankNullAndMalformedRanges(String range) {
        assertThat(SpiVersion.isCompatible("1.0.0", range)).isFalse();
        assertThat(SpiVersion.isCompatible(range)).isFalse();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "1.0", "1.0.0-beta", "abc"})
    void shouldRejectInvalidCurrentVersion(String currentVersion) {
        assertThat(SpiVersion.isCompatible(currentVersion, "*")).isFalse();
        assertThat(SpiVersion.isCompatible(currentVersion, ">=1.0.0")).isFalse();
    }
}
