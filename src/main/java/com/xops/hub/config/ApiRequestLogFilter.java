package com.xops.hub.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Time the entire request, including session restoration, queueing and response serialization. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class ApiRequestLogFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(ApiRequestLogFilter.class);
    private static final Set<String> ENTRY_ROUTES = Set.of(
            "/api/auth/x/status", "/api/usage/checkin", "/api/analyze/bundle", "/api/analyze/bundle/refresh");

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !RequestSecuritySupport.requestPath(request).startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long started = System.nanoTime();
        String id = UUID.randomUUID().toString();
        response.setHeader("X-Request-Id", id);
        try (var scope = MDC.putCloseable("requestId", id)) {
            try {
                chain.doFilter(request, response);
            } catch (IOException | ServletException | RuntimeException ex) {
                log.warn("api_request request_id={} route={} result=aborted elapsed_ms={} reason={}",
                        id, route(request), elapsedMillis(started), ex.getClass().getSimpleName());
                throw ex;
            }
            long elapsed = elapsedMillis(started);
            int status = response.getStatus();
            String route = route(request);
            if (status >= 400 || elapsed >= 1000 || ENTRY_ROUTES.contains(route)) {
                log.atLevel(status >= 500 ? org.slf4j.event.Level.WARN : org.slf4j.event.Level.INFO)
                        .log("api_request request_id={} method={} route={} status={} elapsed_ms={} queue_ms={}",
                                id, request.getMethod(), route, status, elapsed,
                                response.containsHeader("X-Throttle-Delay-Ms") ? response.getHeader("X-Throttle-Delay-Ms") : "0");
            }
        }
    }

    private static String route(HttpServletRequest request) {
        // Use the Spring route template. A raw URI can contain account or content identifiers.
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return pattern == null ? "unmapped" : pattern.toString();
    }

    private static long elapsedMillis(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }
}
