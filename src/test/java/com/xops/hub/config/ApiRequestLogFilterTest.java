package com.xops.hub.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class ApiRequestLogFilterTest {
    @Test
    void logsTheRouteTemplateAndServerIdWithoutPrivateInputs(CapturedOutput output) throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/content-assistant/tasks/private-id");
        request.setQueryString("token=private-value");
        request.addHeader("X-Request-Id", "untrusted-id");
        var response = new MockHttpServletResponse();
        new ApiRequestLogFilter().doFilter(request, response, (req, res) -> {
            req.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/content-assistant/tasks/{id}");
            assertThat(MDC.get("requestId")).isNotBlank().isEqualTo(response.getHeader("X-Request-Id"));
            response.setStatus(503);
        });
        assertThat(output.getAll()).contains("route=/api/content-assistant/tasks/{id}", "status=503", "elapsed_ms=",
                "request_id=" + response.getHeader("X-Request-Id")).doesNotContain("private-id", "private-value", "untrusted-id");
        assertThat(MDC.get("requestId")).isNull();
    }

    @Test
    void anAbortedRequestDoesNotReportSuccessOrLeakContext(CapturedOutput output) {
        var request = new MockHttpServletRequest("GET", "/api/analyze/bundle");
        var response = new MockHttpServletResponse();
        assertThatThrownBy(() -> new ApiRequestLogFilter().doFilter(request, response, (req, res) -> {
            throw new IllegalStateException("raw details");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(output.getAll()).contains("result=aborted").doesNotContain("status=200", "raw details");
        assertThat(MDC.get("requestId")).isNull();
    }
}
