package com.craftpilot.runtime.platform;

import com.craftpilot.common.ApiFailure;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Business -> agent platform (U4-3, design 11.1): {@code POST /v1/research:create} and {@code /v1/research:cancel}
 * behind the service credential. A platform that cannot be reached or fails answers 503
 * {@code AGENT_PLATFORM_UNAVAILABLE}; a request it refuses answers 502 {@code AGENT_PLATFORM_REJECTED}. Neither
 * carries the platform's response body.
 */
@Component
public class AgentPlatformClient {
    private static final Logger LOG = LoggerFactory.getLogger(AgentPlatformClient.class);
    private static final MediaType JSON_TYPE = MediaType.get("application/json");

    /** The authorization snapshot of a ticket; ticket and run ids are the business ids. */
    public record CreateRequest(UUID merchantId, UUID surveyId, UUID ticketId, UUID runId, String objective,
                                List<UUID> revisionIds, UUID createdBy, Instant deadlineAt, String sourceType,
                                String idempotencyKey) {}

    public record Created(UUID ticketId, UUID runId, String status, boolean created) {}

    /** One {@code runtime_event} row of a platform run (same shape as the business side's). */
    public record Event(long seq, String eventType, String payloadJson) {}

    /** Events after a sequence, and the platform run's status when they were read. */
    public record Events(List<Event> events, String status) {}

    /** Outbox event type (payload: ticketId, reason, idempotencyKey) delivered by OutboxDispatcher to {@link #cancel}. */
    public static final String CANCEL_EVENT = "AGENT_PLATFORM_CANCEL";

    private final AgentPlatformProperties properties;
    private final ObjectMapper mapper;
    private final OkHttpClient http;

    public AgentPlatformClient(AgentPlatformProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.http = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(3))
                .readTimeout(Duration.ofSeconds(10))
                .build();
    }

    public Created create(CreateRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("merchantId", request.merchantId());
        body.put("surveyId", request.surveyId());
        body.put("ticketId", request.ticketId());
        body.put("runId", request.runId());
        body.put("objective", request.objective());
        body.put("revisionIds", request.revisionIds());
        body.put("createdBy", request.createdBy());
        body.put("deadlineAt", request.deadlineAt() == null ? null : request.deadlineAt().toString());
        body.put("sourceType", request.sourceType());
        body.put("workflowId", AgentPlatformProperties.WORKFLOW);
        body.put("idempotencyKey", request.idempotencyKey());
        JsonNode out = post("/v1/research:create", body);
        return new Created(UUID.fromString(out.get("ticketId").asString()), UUID.fromString(out.get("runId").asString()),
                out.get("status").asString(), out.get("created").asBoolean());
    }

    public String cancel(UUID merchantId, UUID ticketId, String reason, String idempotencyKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("merchantId", merchantId);
        body.put("ticketId", ticketId);
        body.put("reason", reason);
        body.put("idempotencyKey", idempotencyKey);
        return post("/v1/research:cancel", body).get("status").asString();
    }

    /** {@code GET /v1/runs/{runId}/events?merchantId=&afterSeq=}: the platform run's events after {@code afterSeq}. */
    public Events events(UUID merchantId, UUID runId, long afterSeq) {
        JsonNode out = send(new Request.Builder()
                .url(properties.baseUrl() + "/v1/runs/" + runId + "/events?merchantId=" + merchantId
                        + "&afterSeq=" + afterSeq)
                .get(), "/v1/runs/{runId}/events");
        List<Event> events = new java.util.ArrayList<>();
        for (JsonNode event : out.path("events")) {
            events.add(new Event(event.path("seq").asLong(), event.path("eventType").asString(),
                    mapper.writeValueAsString(event.path("payload"))));
        }
        return new Events(events, out.path("status").asString(""));
    }

    private JsonNode post(String path, Map<String, Object> body) {
        return send(new Request.Builder()
                .url(properties.baseUrl() + path)
                .post(RequestBody.create(mapper.writeValueAsString(body), JSON_TYPE)), path);
    }

    private JsonNode send(Request.Builder builder, String path) {
        if (!properties.configured()) {
            throw ApiFailure.badRequest("WORKFLOW_DISABLED", "Workflow agent-platform is not enabled");
        }
        Request request = builder.header("Authorization", "Bearer " + properties.secret()).build();
        try (var response = http.newCall(request).execute()) {
            String text = response.body() == null ? "" : response.body().string();
            if (response.isSuccessful()) {
                return mapper.readTree(text);
            }
            String code = platformCode(text);
            LOG.warn("agent_platform_refused path={} status={} code={}", path, response.code(), code);
            if (response.code() >= 500) {
                throw ApiFailure.unavailable("AGENT_PLATFORM_UNAVAILABLE", "Agent platform is unavailable");
            }
            throw ApiFailure.badGateway("AGENT_PLATFORM_REJECTED", "Agent platform rejected the request");
        } catch (IOException ex) {
            LOG.warn("agent_platform_unreachable path={} type={}", path, ex.getClass().getSimpleName());
            throw ApiFailure.unavailable("AGENT_PLATFORM_UNAVAILABLE", "Agent platform is unavailable");
        }
    }

    private String platformCode(String text) {
        try {
            JsonNode node = mapper.readTree(text);
            return node.has("code") ? node.get("code").asString() : "";
        } catch (Exception ex) {
            return "";
        }
    }
}
