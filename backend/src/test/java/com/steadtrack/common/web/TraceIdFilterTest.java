package com.steadtrack.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.steadtrack.common.util.TraceIds;
import jakarta.servlet.FilterChain;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class TraceIdFilterTest {

    private final TraceIdFilter filter = new TraceIdFilter();

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void reusesValidRequestIdAndCleansMdc() throws Exception {
        MockHttpServletRequest request = get("/api/v1/projects");
        request.addHeader(TraceIds.HEADER, "req-2026-abc");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> traceDuringChain = new AtomicReference<>();

        filter.doFilter(request, response, capture(traceDuringChain));

        assertThat(traceDuringChain.get()).isEqualTo("req-2026-abc");
        assertThat(response.getHeader(TraceIds.HEADER)).isEqualTo("req-2026-abc");
        assertThat(MDC.get(TraceIds.MDC_KEY)).isNull();
    }

    @Test
    void generatesIdWhenHeaderMissing() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> traceDuringChain = new AtomicReference<>();

        filter.doFilter(get("/api/v1/projects"), response, capture(traceDuringChain));

        assertThat(traceDuringChain.get()).matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
        assertThat(response.getHeader(TraceIds.HEADER)).isEqualTo(traceDuringChain.get());
    }

    @Test
    void generatesIdWhenHeaderInvalid() throws Exception {
        MockHttpServletRequest request = get("/api/v1/projects");
        request.addHeader(TraceIds.HEADER, "bad_id_with_underscore");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> traceDuringChain = new AtomicReference<>();

        filter.doFilter(request, response, capture(traceDuringChain));

        assertThat(traceDuringChain.get()).isNotEqualTo("bad_id_with_underscore");
        assertThat(traceDuringChain.get()).matches("[0-9a-f\\-]{36}");
    }

    @Test
    void generatesIdWhenHeaderTooLong() throws Exception {
        MockHttpServletRequest request = get("/api/v1/projects");
        request.addHeader(TraceIds.HEADER, "a".repeat(65));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> traceDuringChain = new AtomicReference<>();

        filter.doFilter(request, response, capture(traceDuringChain));

        assertThat(traceDuringChain.get()).hasSize(36);
    }

    @Test
    void mdcIsCleanedEvenWhenChainFails() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain failing = (req, res) -> {
            throw new IllegalStateException("boom");
        };

        assertThatThrownBy(() -> filter.doFilter(get("/boom"), response, failing))
                .isInstanceOf(IllegalStateException.class);
        assertThat(MDC.get(TraceIds.MDC_KEY)).isNull();
    }

    private static MockHttpServletRequest get(String uri) {
        return new MockHttpServletRequest("GET", uri);
    }

    private static FilterChain capture(AtomicReference<String> traceDuringChain) {
        return (request, response) -> traceDuringChain.set(MDC.get(TraceIds.MDC_KEY));
    }
}