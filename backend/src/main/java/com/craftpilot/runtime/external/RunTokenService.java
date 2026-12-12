package com.craftpilot.runtime.external;

import com.craftpilot.common.ApiFailure;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Run tokens (contract 2.3): {@code v1.<base64url payload>.<base64url HMAC-SHA256>}. The signature only proves the
 * token was issued here; whether the run, epoch and worker are still current is checked against the database on
 * every call ({@link ExternalRunService}). Tokens are never logged.
 */
@Component
public class RunTokenService {
    private static final String VERSION = "v1";
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final byte[] key;

    @Autowired
    public RunTokenService(InternalProperties properties) {
        this.key = properties.runTokenKey();
    }

    /** For tests and tools: a service with an explicit key. */
    public RunTokenService(String key) {
        this.key = key.getBytes(StandardCharsets.UTF_8);
    }

    public String issue(RunTokenClaims claims) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("merchantId", claims.merchantId().toString());
        payload.put("runId", claims.runId().toString());
        payload.put("surveyId", claims.surveyId().toString());
        payload.put("ticketId", claims.ticketId().toString());
        payload.put("taskId", claims.taskId().toString());
        payload.put("leaseEpoch", claims.leaseEpoch());
        payload.put("workerId", claims.workerId());
        payload.put("exp", claims.exp());
        payload.put("revisionIds", claims.revisionIds().stream().map(UUID::toString).toList());
        String body = VERSION + "." + B64.encodeToString(JSON.writeValueAsBytes(payload));
        return body + "." + B64.encodeToString(sign(body));
    }

    /**
     * Checks the signature and expiry (contract 2.3, step 1) and returns the claims; any problem is a 401
     * RUN_TOKEN_INVALID without detail, so a caller cannot probe which part was wrong.
     */
    public RunTokenClaims verify(String token) {
        if (token == null || token.isBlank()) {
            throw invalid();
        }
        String[] parts = token.strip().split("\\.", -1);
        if (parts.length != 3 || !VERSION.equals(parts[0])) {
            throw invalid();
        }
        String body = parts[0] + "." + parts[1];
        byte[] presented;
        try {
            presented = B64D.decode(parts[2]);
        } catch (IllegalArgumentException ex) {
            throw invalid();
        }
        if (!MessageDigest.isEqual(sign(body), presented)) {
            throw invalid();
        }
        RunTokenClaims claims;
        try {
            JsonNode node = JSON.readTree(B64D.decode(parts[1]));
            List<UUID> revisionIds = new ArrayList<>();
            for (JsonNode revision : node.path("revisionIds")) {
                revisionIds.add(UUID.fromString(revision.asText()));
            }
            claims = new RunTokenClaims(
                    UUID.fromString(node.path("merchantId").asText()),
                    UUID.fromString(node.path("runId").asText()),
                    UUID.fromString(node.path("surveyId").asText()),
                    UUID.fromString(node.path("ticketId").asText()),
                    UUID.fromString(node.path("taskId").asText()),
                    node.path("leaseEpoch").asLong(),
                    node.path("workerId").asText(),
                    node.path("exp").asLong(),
                    revisionIds);
        } catch (RuntimeException ex) {
            throw invalid();
        }
        if (claims.exp() <= Instant.now().toEpochMilli()) {
            throw invalid();
        }
        return claims;
    }

    private byte[] sign(String body) {
        if (key.length == 0) {
            // the switch is off: no key, so no token is valid
            throw invalid();
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(body.getBytes(StandardCharsets.US_ASCII));
        } catch (java.security.GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    private static ApiFailure invalid() {
        return ApiFailure.unauthenticated("RUN_TOKEN_INVALID", "Run token is invalid or expired");
    }
}
