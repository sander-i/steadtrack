package com.steadtrack.ai.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.dto.AiDtos.AiJobResponse;
import com.steadtrack.ai.dto.AiDtos.RetryRequest;
import com.steadtrack.ai.service.AiJobBugLinkService;
import com.steadtrack.ai.service.AiJobService;
import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BusinessException;
import org.junit.jupiter.api.Test;

/** STEADTRACK-99：AiJobController retry-branch 端点参数合并与异常透传单元测试。 */
class AiJobControllerRetryBranchTest {

    private final AiJobService jobService = mock(AiJobService.class);
    private final AiJobBugLinkService bugLinkService = mock(AiJobBugLinkService.class);
    private final AiJobController controller = new AiJobController(jobService, bugLinkService);
    private final SteadTrackPrincipal principal = new SteadTrackPrincipal(3L, "owner", false);

    @Test
    void retryBranchPrefersBodyIdempotencyKeyOverHeader() {
        AiJobResponse response = mock(AiJobResponse.class);
        when(jobService.retryBranch(42L, new RetryRequest("fb", "body-key"), 3L))
                .thenReturn(response);

        ApiResponse<AiJobResponse> result = controller.retryBranch(
                42L, "hdr-key", new RetryRequest("fb", "body-key"), principal);

        assertThat(result.code()).isEqualTo(ErrorCode.SUCCESS.code());
        assertThat(result.data()).isSameAs(response);
        verify(jobService).retryBranch(42L, new RetryRequest("fb", "body-key"), 3L);
    }

    @Test
    void retryBranchFallsBackToHeaderWhenBodyKeyBlankOrMissing() {
        AiJobResponse first = mock(AiJobResponse.class);
        when(jobService.retryBranch(1L, new RetryRequest("fb", "hdr-key"), 3L))
                .thenReturn(first);
        assertThat(controller.retryBranch(1L, "hdr-key",
                new RetryRequest("fb", "  "), principal).data()).isSameAs(first);

        AiJobResponse second = mock(AiJobResponse.class);
        when(jobService.retryBranch(2L, new RetryRequest(null, "hdr-key"), 3L))
                .thenReturn(second);
        assertThat(controller.retryBranch(2L, "hdr-key", null, principal).data())
                .isSameAs(second);

        AiJobResponse third = mock(AiJobResponse.class);
        when(jobService.retryBranch(3L, new RetryRequest(null, null), 0L))
                .thenReturn(third);
        assertThat(controller.retryBranch(3L, null, null, null).data()).isSameAs(third);
        assertThat(controller.retryBranch(4L, " ", new RetryRequest("fb", null),
                principal).data()).isNull();
    }

    @Test
    void retryBranchPassesActorIdFromPrincipal() {
        AiJobResponse response = mock(AiJobResponse.class);
        when(jobService.retryBranch(anyLong(), any(RetryRequest.class), anyLong()))
                .thenReturn(response);

        controller.retryBranch(7L, null, new RetryRequest("x", "k"),
                new SteadTrackPrincipal(88L, "admin", true));

        verify(jobService).retryBranch(7L, new RetryRequest("x", "k"), 88L);
    }

    @Test
    void retryStillFallsBackToHeaderKey() {
        AiJobResponse response = mock(AiJobResponse.class);
        when(jobService.retry(5L, new RetryRequest("fb", "retry-hdr"), 3L))
                .thenReturn(response);

        ApiResponse<AiJobResponse> result = controller.retry(
                5L, "retry-hdr", new RetryRequest("fb", null), principal);

        assertThat(result.code()).isEqualTo(ErrorCode.SUCCESS.code());
        assertThat(result.data()).isSameAs(response);
        verify(jobService).retry(5L, new RetryRequest("fb", "retry-hdr"), 3L);
    }

    @Test
    void retryBranchPropagatesMergeSetConflict() {
        BusinessException conflict = new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                "AI_JOB_IN_MERGE_SET: job 42 in MS-5", null, 409);
        when(jobService.retryBranch(42L, new RetryRequest(null, null), 3L))
                .thenThrow(conflict);

        assertThatThrownBy(() -> controller.retryBranch(42L, null,
                new RetryRequest(null, null), principal))
                .isSameAs(conflict)
                .extracting(ex -> ((BusinessException) ex).getHttpStatusOverride())
                .isEqualTo(409);
    }
}
