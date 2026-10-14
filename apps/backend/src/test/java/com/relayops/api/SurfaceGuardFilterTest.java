package com.relayops.api;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-055 결정 3: 경로와 신원이 맞지 않으면 403 SURFACE_MISMATCH. */
class SurfaceGuardFilterTest {
    private final SurfaceGuardFilter filter = new SurfaceGuardFilter();

    private MockHttpServletResponse run(String path, String header) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.addHeader("X-Organization-Id", "1");
        if (header != null) request.addHeader(header, "1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        if (response.getStatus() == 200) assertThat(chain.getRequest()).isNotNull();
        return response;
    }

    @Test
    void customerPathWithActorIsRejected() throws Exception {
        MockHttpServletResponse response = run("/api/customer/conversations/bootstrap", "X-Actor-Id");
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("SURFACE_MISMATCH");
    }

    @Test
    void consolePathWithCustomerIsRejected() throws Exception {
        MockHttpServletResponse response = run("/api/console/bootstrap", "X-Customer-Id");
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("SURFACE_MISMATCH");
    }

    @Test
    void matchingIdentityPasses() throws Exception {
        assertThat(run("/api/customer/conversations/bootstrap", "X-Customer-Id").getStatus()).isEqualTo(200);
        assertThat(run("/api/console/bootstrap", "X-Actor-Id").getStatus()).isEqualTo(200);
        assertThat(run("/actuator/health", "X-Actor-Id").getStatus()).isEqualTo(200);
    }
}
