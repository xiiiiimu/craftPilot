package com.craftpilot.runtime.external;

import com.craftpilot.common.ApiError;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Keeps the main port and the management port apart (contract 2.1, 2.2), before Spring Security runs:
 * <ul>
 *   <li>{@code /internal/**} on any port other than the management port: 404 (also when the switch is off);</li>
 *   <li>any other path on the management port: 404;</li>
 *   <li>{@code /internal/**} on the management port without the service credential
 *       ({@code Authorization: Bearer <worker-secret>}): 401 UNAUTHENTICATED.</li>
 * </ul>
 * The port is the one the request actually arrived on, not the Host header.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1) // right after TraceFilter, so errors carry a trace id
public class InternalEndpointFilter extends OncePerRequestFilter {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BEARER = "Bearer ";

    private final InternalServer server;
    private final InternalProperties properties;

    public InternalEndpointFilter(InternalServer server, InternalProperties properties) {
        this.server = server;
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        boolean internalPath = path.equals("/internal") || path.startsWith("/internal/");
        boolean managementPort = server.enabled() && request.getLocalPort() == server.localPort();
        if (internalPath != managementPort) {
            write(response, HttpServletResponse.SC_NOT_FOUND, "NOT_FOUND", "Resource not found");
            return;
        }
        if (internalPath) {
            String header = request.getHeader("Authorization");
            String presented = header != null && header.startsWith(BEARER) ? header.substring(BEARER.length()) : null;
            if (!properties.matchesWorkerSecret(presented)) {
                write(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHENTICATED", "Authentication required");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    private static void write(HttpServletResponse response, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getOutputStream().write(JSON.writeValueAsBytes(ApiError.of(code, message, false)));
    }
}
