package com.craftpilot.runtime.platform;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.runtime.checkpoint.CheckpointService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * U4: the terminal state of a platform run, reported by the agent platform, applied to the passive pointer
 * {@code agent_run} and its ticket, attempt and assignment with the same writes as AgentLoop.succeed / fail / cancel.
 * Idempotent: the same terminal status again answers the current state; a different terminal status than the one the
 * pointer already holds (e.g. cancelled here while the platform succeeded) is refused with RUN_TERMINAL_CONFLICT.
 */
@Service
public class AgentPlatformTerminalService {
    private static final List<String> STATUSES = List.of("SUCCEEDED", "FAILED", "CANCELLED");
    private static final List<String> TERMINAL = List.of("SUCCEEDED", "FAILED", "CANCELLED", "EXPIRED");

    private final JdbcClient jdbc;
    private final CheckpointService checkpoints;
    private final ObjectMapper mapper;

    public AgentPlatformTerminalService(JdbcClient jdbc, CheckpointService checkpoints, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.checkpoints = checkpoints;
        this.mapper = mapper;
    }

    private record Pointer(UUID surveyId, UUID ticketId, String status, String terminalReason) {}

    @Transactional
    public Map<String, Object> apply(UUID merchant, UUID runId, String status, String terminalReason,
                                     Map<String, Object> finalOutput) {
        if (merchant == null || status == null || !STATUSES.contains(status)) {
            throw ApiFailure.invalid("merchantId and a terminal status (SUCCEEDED, FAILED, CANCELLED) are required");
        }
        String reason = terminalReason == null || terminalReason.isBlank() ? null
                : terminalReason.length() > 160 ? terminalReason.substring(0, 160) : terminalReason;
        Pointer pointer = jdbc.sql("""
                SELECT survey_id, ticket_id, status, terminal_reason FROM agent_run
                WHERE merchant_id = :m AND id = :id AND workflow_id = :wf
                FOR UPDATE
                """).param("m", merchant).param("id", runId).param("wf", AgentPlatformProperties.WORKFLOW)
                .query((rs, i) -> new Pointer(rs.getObject("survey_id", UUID.class),
                        rs.getObject("ticket_id", UUID.class), rs.getString("status"),
                        rs.getString("terminal_reason")))
                .optional().orElseThrow(ApiFailure::notFound);
        if (TERMINAL.contains(pointer.status())) {
            if (!pointer.status().equals(status)) {
                throw ApiFailure.conflict("RUN_TERMINAL_CONFLICT", "Run already ended with another status");
            }
            return view(merchant, runId, pointer.ticketId(), pointer.status(), pointer.terminalReason(), false);
        }
        jdbc.sql("""
                UPDATE agent_run SET status = :status, terminal_reason = :reason,
                       final_output_json = COALESCE(CAST(:out AS jsonb), final_output_json),
                       current_node = CASE WHEN :status = 'SUCCEEDED' THEN 'publish' ELSE current_node END,
                       lease_epoch = lease_epoch + 1, version = version + 1, updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", runId).param("status", status).param("reason", reason)
                .param("out", finalOutput == null ? null : mapper.writeValueAsString(finalOutput)).update();
        String attempt = status;
        String assignment = switch (status) {
            case "SUCCEEDED" -> "DONE";
            case "CANCELLED" -> "CANCELLED";
            default -> "FAILED";
        };
        jdbc.sql("""
                UPDATE agent_run_attempt SET status = :status, updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = (SELECT attempt_id FROM agent_run WHERE merchant_id = :m AND id = :run)
                  AND status IN ('PENDING','EXECUTING')
                """).param("m", merchant).param("run", runId).param("status", attempt).update();
        jdbc.sql("""
                UPDATE assignment SET status = :status, finished_at = clock_timestamp(), terminal_reason = :reason
                WHERE merchant_id = :m AND status IN ('READY','CLAIMED') AND id = (
                    SELECT a.assignment_id FROM agent_run_attempt a
                    JOIN agent_run r ON r.merchant_id = a.merchant_id AND r.attempt_id = a.id
                    WHERE r.merchant_id = :m AND r.id = :run)
                """).param("m", merchant).param("run", runId).param("status", assignment).param("reason", reason)
                .update();
        String ticket = switch (status) {
            case "SUCCEEDED" -> "COMPLETED";
            case "CANCELLED" -> "CANCELLED";
            default -> "FAILED";
        };
        jdbc.sql("""
                UPDATE ticket SET status = :status, terminal_reason = COALESCE(:reason, terminal_reason),
                       version = version + 1, updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :t AND status NOT IN ('COMPLETED','FAILED','CANCELLED','EXPIRED')
                """).param("m", merchant).param("t", pointer.ticketId()).param("status", ticket)
                .param("reason", reason).update();
        Map<String, Object> payload = new LinkedHashMap<>();
        if (reason != null) {
            payload.put("reason", reason);
        }
        payload.put("source", AgentPlatformProperties.WORKFLOW);
        checkpoints.appendEvent(merchant, pointer.surveyId(), runId, "RUN_" + status, payload);
        return view(merchant, runId, pointer.ticketId(), status, reason, true);
    }

    private Map<String, Object> view(UUID merchant, UUID runId, UUID ticketId, String status, String reason,
                                     boolean applied) {
        String ticketStatus = jdbc.sql("SELECT status FROM ticket WHERE merchant_id = :m AND id = :t")
                .param("m", merchant).param("t", ticketId).query(String.class).single();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", runId);
        out.put("status", status);
        out.put("terminalReason", reason);
        out.put("ticketStatus", ticketStatus);
        out.put("applied", applied);
        return out;
    }
}
