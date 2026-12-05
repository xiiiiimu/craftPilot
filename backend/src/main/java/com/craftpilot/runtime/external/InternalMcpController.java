package com.craftpilot.runtime.external;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * {@code /internal/mcp} (contract 5.1): Streamable HTTP with JSON responses only. GET (the server-to-client SSE
 * stream) and DELETE (session termination) are not offered: 405.
 */
@RestController
@RequestMapping("/internal/mcp")
public class InternalMcpController {
    static final String SESSION = "Mcp-Session-Id";

    private final ExternalMcpServer server;

    public InternalMcpController(ExternalMcpServer server) {
        this.server = server;
    }

    @PostMapping
    ResponseEntity<Object> post(@RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false) String token,
                                @RequestHeader(name = SESSION, required = false) String session,
                                @RequestBody(required = false) JsonNode request) {
        ExternalMcpServer.Response response = server.handle(token, session, request);
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(response.status());
        if (response.sessionId() != null) {
            builder.header(SESSION, response.sessionId());
        }
        if (response.body() == null) {
            return builder.build();
        }
        return builder.contentType(MediaType.APPLICATION_JSON).body(response.body());
    }

    @GetMapping
    ResponseEntity<Void> stream() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header("Allow", "POST").build();
    }

    @DeleteMapping
    ResponseEntity<Void> terminate() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header("Allow", "POST").build();
    }
}
