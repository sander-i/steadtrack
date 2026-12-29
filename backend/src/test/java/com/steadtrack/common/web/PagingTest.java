package com.steadtrack.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.steadtrack.common.api.ErrorCode;
import org.junit.jupiter.api.Test;

class PagingTest {

    @Test
    void validPageAndSizePassThrough() {
        assertThat(Paging.page(1)).isEqualTo(1);
        assertThat(Paging.page(42)).isEqualTo(42);
        assertThat(Paging.size(20)).isEqualTo(20);
        assertThat(Paging.size(100)).isEqualTo(100);
        assertThat(Paging.size(50, 50)).isEqualTo(50);
    }

    @Test
    void pageBelowOneIsRejectedInsteadOfClamped() {
        assertThatThrownBy(() -> Paging.page(0))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("page")
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> Paging.page(-3)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void sizeOutOfRangeIsRejected() {
        assertThatThrownBy(() -> Paging.size(0)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> Paging.size(101)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> Paging.size(51, 50)).isInstanceOf(BadRequestException.class);
    }
}
