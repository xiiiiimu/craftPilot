package com.craftpilot.runtime.external;

import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * External-worker lifecycle endpoints (contract section 3). Served only on the management port, behind the service
 * credential ({@link InternalEndpointFilter}); run-scoped calls also need {@code X-Run-Token}. A missing token is
 * treated like an invalid one (401 RUN_TOKEN_INVALID).
 */
@RestController
@RequestMapping("/internal/v1")
public class InternalWorkerController {
    static final String RUN_TOKEN = "X-Run-Token";

    public record ClaimRequest(String workerId) {}

    public record AbandonRequest(String reason) {}

    private final ExternalRunService runs;
    private final ExternalFinalService finals;

    public InternalWorkerController(ExternalRunService runs, ExternalFinalService finals) {
        this.runs = runs;
        this.finals = finals;
    }

    @PostMapping("/runs:claim")
    ResponseEntity<Map<String, Object>> claim(@RequestBody ClaimRequest request) {
        return runs.claim(request.workerId())
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/runs/{runId}/heartbeat")
    Map<String, Object> heartbeat(@PathVariable UUID runId,
                                  @RequestHeader(name = RUN_TOKEN, required = false) String token) {
        return runs.heartbeat(token, runId);
    }

    @PostMapping("/runs/{runId}/abandon")
    ResponseEntity<Void> abandon(@PathVariable UUID runId,
                                 @RequestHeader(name = RUN_TOKEN, required = false) String token,
                                 @RequestBody(required = false) AbandonRequest request) {
        runs.abandon(token, runId, request == null ? null : request.reason());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/runs/{runId}/final")
    Map<String, Object> submitFinal(@PathVariable UUID runId,
                                    @RequestHeader(name = RUN_TOKEN, required = false) String token,
                                    @RequestBody(required = false) JsonNode request) {
        return finals.submit(token, runId, request);
    }

    @GetMapping("/runs/{runId}/transcript")
    Map<String, Object> transcript(@PathVariable UUID runId,
                                   @RequestHeader(name = RUN_TOKEN, required = false) String token) {
        return finals.transcript(token, runId);
    }
}
