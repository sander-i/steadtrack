package com.steadtrack.stats.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.metrics.SteadTrackMetrics;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.project.api.StatsProjectPort.ProjectRef;
import com.steadtrack.stats.config.StatsProperties;
import com.steadtrack.stats.controller.StatsExportParams;
import com.steadtrack.stats.repository.StatsQueryRepository;
import com.steadtrack.stats.service.StatsAccessService.StatsScope;
import com.steadtrack.workitem.repository.WorkItemMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * 导出类型归一化与行数上限（5010/5011）。
 */
class StatsExportServiceTest {

    @Test
    void normalizeTypeAcceptsOnlySupportedValues() {
        assertThat(StatsExportService.normalizeType("monthly")).isEqualTo("monthly");
        assertThat(StatsExportService.normalizeType(" ANNUAL ")).isEqualTo("annual");
        assertThat(StatsExportService.normalizeType("Items")).isEqualTo("items");
    }

    @Test
    void normalizeTypeMapsUnknownToInvalidTag() {
        assertThat(StatsExportService.normalizeType(null)).isEqualTo("invalid");
        assertThat(StatsExportService.normalizeType(" ")).isEqualTo("invalid");
        assertThat(StatsExportService.normalizeType("xml")).isEqualTo("invalid");
    }

    @Test
    void emptyResultIs5010() {
        assertThatThrownBy(() -> StatsExportService.checkExportable(0, 100))
                .isInstanceOf(BadRequestException.class)
                .extracting(ex -> ((BadRequestException) ex).getErrorCode())
                .isEqualTo(ErrorCode.EXPORT_NO_DATA);
    }

    @Test
    void overLimitIs5011ButBoundaryPasses() {
        assertThatCode(() -> StatsExportService.checkExportable(100, 100))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> StatsExportService.checkExportable(101, 100))
                .isInstanceOf(BadRequestException.class)
                .extracting(ex -> ((BadRequestException) ex).getErrorCode())
                .isEqualTo(ErrorCode.EXPORT_LIMIT_EXCEEDED);
    }

    @Test
    void itemsExportReadsConfiguredLimitBeforeWriting() throws Exception {
        StatsProperties properties = new StatsProperties();
        properties.setMaxExportRows(2);
        StatsAccessService access = mock(StatsAccessService.class);
        when(access.resolveExport(eq("PAY"), any())).thenReturn(new StatsScope("PAY",
                List.of(new ProjectRef(1L, "PAY", "支付", "ACTIVE"))));
        WorkItemMapper mapper = mock(WorkItemMapper.class);
        when(mapper.countSearch(any())).thenReturn(3L);
        StatsExportService service = new StatsExportService(mock(StatsQueryService.class), access,
                mock(StatsQueryRepository.class), mapper, properties,
                new SteadTrackMetrics(new SimpleMeterRegistry()));

        StatsExportParams params = new StatsExportParams();
        params.setType(List.of("items"));
        params.setProject("PAY");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThatThrownBy(() -> service.export(params, response,
                new SteadTrackPrincipal(1L, "u", false)))
                .isInstanceOf(BadRequestException.class)
                .extracting(ex -> ((BadRequestException) ex).getErrorCode())
                .isEqualTo(ErrorCode.EXPORT_LIMIT_EXCEEDED);
        assertThat(response.getContentAsString()).isEmpty();
    }
}