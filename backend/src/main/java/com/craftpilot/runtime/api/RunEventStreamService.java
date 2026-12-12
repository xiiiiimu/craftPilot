package com.craftpilot.runtime.api;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.runtime.platform.AgentPlatformClient;
import com.craftpilot.runtime.platform.AgentPlatformProperties;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

/**
 * U0-6 SSE of one run's events. Event id is {@code runtime_event.seq}, so {@code Last-Event-ID} resumes after that
 * sequence. Authorization is the same group-membership check as the run query. Runs of workflow
 * {@code agent-platform} keep their events in the Agent DB: the stream polls the platform's
 * {@code GET /v1/runs/{runId}/events} instead (same seq, type and payload), and ends when the platform run is terminal.
 */
@Service
public class RunEventStreamService {
    private static final Set<String> STREAMED = Set.of(
            "TURN_STARTED", "TOOL_CALL", "TOOL_RESULT", "FINAL_ANSWER", "RUN_FAILED", "RUN_CANCELLED");
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "CANCELLED", "EXPIRED");

    private final JdbcClient jdbc;
    private final RuntimeQueryService queries;
    private final ObjectMapper mapper;
    private final AgentPlatformClient platform;
    private final boolean enabled;

    public RunEventStreamService(JdbcClient jdbc, RuntimeQueryService queries, ObjectMapper mapper,
                                 AgentPlatformClient platform,
                                 @Value("${craftpilot.runtime.run-event-stream:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.queries = queries;
        this.mapper = mapper;
        this.platform = platform;
        this.enabled = enabled;
    }

    public SseEmitter open(UUID actor, UUID merchant, UUID runId, String lastEventId) {
        if (!enabled) {
            throw ApiFailure.notFound();
        }
        queries.requireRunAccess(actor, merchant, runId);
        long after = 0;
        if (lastEventId != null && !lastEventId.isBlank()) {
            try {
                after = Long.parseLong(lastEventId.trim());
            } catch (NumberFormatException ex) {
                throw ApiFailure.invalid("Last-Event-ID must be a runtime event sequence");
            }
        }
        boolean onPlatform = AgentPlatformProperties.WORKFLOW.equals(jdbc.sql("""
                SELECT workflow_id FROM agent_run WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", runId).query(String.class).optional().orElse(null));
        SseEmitter emitter = new SseEmitter(120_000L);
        long startAfter = after;
        Thread worker = new Thread(() -> {
            if (onPlatform) {
                pumpPlatform(emitter, merchant, runId, startAfter);
            } else {
                pump(emitter, merchant, runId, startAfter);
            }
        }, "run-stream-" + runId);
        worker.setDaemon(true);
        worker.start();
        return emitter;
    }

    private void pump(SseEmitter emitter, UUID merchant, UUID runId, long after) {
        long cursor = after;
        long deadline = System.currentTimeMillis() + 110_000L;
        try {
            while (System.currentTimeMillis() < deadline) {
                List<Map<String, Object>> rows = jdbc.sql("""
                        SELECT seq, event_type, payload_json::text AS payload, created_at
                        FROM runtime_event
                        WHERE merchant_id = :m AND run_id = :run AND seq > :after
                        ORDER BY seq
                        """).param("m", merchant).param("run", runId).param("after", cursor)
                        .query().listOfRows();
                for (Map<String, Object> row : rows) {
                    long seq = ((Number) row.get("seq")).longValue();
                    cursor = seq;
                    String type = String.valueOf(row.get("event_type"));
                    if (!STREAMED.contains(type)) {
                        continue;
                    }
                    String payload = row.get("payload") == null ? "{}" : row.get("payload").toString();
                    emitter.send(SseEmitter.event()
                            .id(Long.toString(seq))
                            .name(type)
                            .data(payload));
                }
                String status = jdbc.sql("""
                        SELECT status FROM agent_run WHERE merchant_id = :m AND id = :id
                        """).param("m", merchant).param("id", runId).query(String.class).optional().orElse("FAILED");
                if (TERMINAL.contains(status) && rows.isEmpty()) {
                    emitter.complete();
                    return;
                }
                Thread.sleep(100);
            }
            emitter.complete();
        } catch (IOException ex) {
            emitter.completeWithError(ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (RuntimeException ex) {
            emitter.completeWithError(ex);
        }
    }

    /** Same loop as {@link #pump} over the platform's event API; a platform that cannot be reached is polled again. */
    private void pumpPlatform(SseEmitter emitter, UUID merchant, UUID runId, long after) {
        long cursor = after;
        long deadline = System.currentTimeMillis() + 110_000L;
        try {
            while (System.currentTimeMillis() < deadline) {
                AgentPlatformClient.Events page;
                try {
                    page = platform.events(merchant, runId, cursor);
                } catch (ApiFailure ex) {
                    Thread.sleep(1_000);
                    continue;
                }
                for (AgentPlatformClient.Event event : page.events()) {
                    cursor = Math.max(cursor, event.seq());
                    if (!STREAMED.contains(event.eventType())) {
                        continue;
                    }
                    emitter.send(SseEmitter.event()
                            .id(Long.toString(event.seq()))
                            .name(event.eventType())
                            .data(event.payloadJson()));
                }
                if (TERMINAL.contains(page.status()) && page.events().isEmpty()) {
                    emitter.complete();
                    return;
                }
                Thread.sleep(page.events().isEmpty() ? 500 : 50);
            }
            emitter.complete();
        } catch (IOException ex) {
            emitter.completeWithError(ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (RuntimeException ex) {
            emitter.completeWithError(ex);
        }
    }
}
