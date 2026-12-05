package com.craftpilot.runtime.external;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * OpenAI-compatible chat completions for external workers (contract 4.1). Management port only, behind the
 * service credential ({@link InternalEndpointFilter}); needs {@code X-Run-Token} and {@code Idempotency-Key}.
 */
@RestController
public class InternalLlmController {
    private final ExternalModelGateway gateway;

    public InternalLlmController(ExternalModelGateway gateway) {
        this.gateway = gateway;
    }

    @PostMapping("/internal/llm/v1/chat/completions")
    ResponseEntity<Map<String, Object>> complete(
            @RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false) String token,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) JsonNode request) {
        ExternalModelGateway.Result result = gateway.complete(token, idempotencyKey, request);
        ResponseEntity.BodyBuilder response = ResponseEntity.ok()
                .header("X-CraftPilot-Turn-No", Integer.toString(result.turnNo()));
        if (!result.overridden().isEmpty()) {
            response.header("X-CraftPilot-Overridden", String.join(",", result.overridden()));
        }
        return response.body(result.body());
    }
}
