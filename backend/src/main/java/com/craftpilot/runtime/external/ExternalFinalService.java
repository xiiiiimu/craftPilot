package com.craftpilot.runtime.external;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.runtime.business.BusinessPort;
import com.craftpilot.runtime.business.BusinessScope;
import com.craftpilot.runtime.checkpoint.CheckpointService;
import com.craftpilot.runtime.release.AgentSpecResolver;
import com.craftpilot.runtime.workflow.FinalAnswerValidator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Final answer and transcript for external workers (contract 6 and 3.4).
 *
 * <p>The worker submits a turn id only. The answer is that turn's {@code response_content} as the gateway stored it
 * (the full reply, not the 900-character summary), so the worker cannot rewrite the model's output; the turn must
 * be the run's latest RESPONSE_COMMITTED turn and carry no tool calls (409 NOT_A_FINAL_TURN). It is judged by the
 * same {@link FinalAnswerValidator} as the Java loop, and Java writes the result: SUCCEEDED (run, task, attempt,
 * assignment, ticket as in AgentLoop), FAILED with the validator's reason, or RETRY with the correction the
 * validator stored on the turn (once per run; a second inconsistent answer is INCONSISTENT_FINAL). Every outcome is
 * a 200 with {@code outcome}; the outcome is stored on the turn, and submitting the same turn again returns it.
 */
@Service
public class ExternalFinalService {
    private static final Logger LOG = LoggerFactory.getLogger(ExternalFinalService.class);

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;
    private final ExternalRunService runs;
    private final FinalAnswerValidator validator;
    private final CheckpointService checkpoints;
    private final BusinessPort business;
    private final AgentSpecResolver specs;
    private final boolean publishResearchReport;
    private final boolean eventStream;

    public ExternalFinalService(JdbcClient jdbc, ObjectMapper mapper, TransactionTemplate tx, ExternalRunService runs,
                                FinalAnswerValidator validator, CheckpointService checkpoints,
                                BusinessPort business, AgentSpecResolver specs,
                                @Value("${craftpilot.runtime.publish-research-report:true}") boolean publishResearchReport,
                                @Value("${craftpilot.runtime.run-event-stream:true}") boolean eventStream) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.tx = tx;
        this.runs = runs;
        this.validator = validator;
        this.checkpoints = checkpoints;
        this.business = business;
        this.specs = specs;
        this.publishResearchReport = publishResearchReport;
        this.eventStream = eventStream;
    }

    public Map<String, Object> submit(String token, UUID runId, JsonNode request) {
        RunTokenClaims claims = runs.verify(token, runId);
        UUID turnId = turnId(request);
        // a retry of a decided submission, while this worker's epoch is still the run's
        Map<String, Object> stored = storedOutcome(claims, turnId);
        if (stored != null) {
            return stored;
        }
        runs.requireActiveFailingDeadline(claims);
        Map<String, Object> result = tx.execute(status -> decide(claims, turnId));
        LOG.info("external_final run={} turn={} epoch={} outcome={}", claims.runId(), turnId, claims.leaseEpoch(),
                result.get("outcome"));
        return result;
    }

    private Map<String, Object> decide(RunTokenClaims claims, UUID turnId) {
        UUID m = claims.merchantId();
        boolean owns = jdbc.sql("""
                SELECT 1 FROM agent_run
                WHERE merchant_id = :m AND id = :run AND lease_epoch = :epoch AND lease_owner = :owner
                  AND lease_until > clock_timestamp() AND status IN ('RUNNING','RECOVERING')
                  AND execution_deadline > clock_timestamp()
                FOR UPDATE
                """).param("m", m).param("run", claims.runId()).param("epoch", claims.leaseEpoch())
                .param("owner", claims.workerId()).query(Integer.class).optional().isPresent();
        if (!owns) {
            runs.requireActive(claims);
            throw ApiFailure.conflict("LEASE_FENCE", "Lease is no longer held by this worker");
        }
        Map<String, Object> stored = storedOutcome(claims, turnId); // a concurrent submission decided meanwhile
        if (stored != null) {
            return stored;
        }
        var latest = jdbc.sql("""
                SELECT id, tool_batch_json::text AS tools, response_content FROM agent_turn
                WHERE merchant_id = :m AND run_id = :run AND status = 'RESPONSE_COMMITTED'
                ORDER BY turn_no DESC LIMIT 1
                """).param("m", m).param("run", claims.runId())
                .query((rs, i) -> new String[] {rs.getString("id"), rs.getString("tools"),
                        rs.getString("response_content")})
                .optional().orElse(null);
        if (latest == null || !turnId.toString().equals(latest[0])
                || (latest[1] != null && !mapper.readTree(latest[1]).isEmpty())) {
            throw ApiFailure.conflict("NOT_A_FINAL_TURN",
                    "turnId must be the run's latest committed turn, without tool calls");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        switch (validator.validate(ExternalModelGateway.LOOP, runs.actor(claims), m, claims.surveyId(),
                claims.runId(), claims.ticketId(), turnId, latest[2])) {
            case FinalAnswerValidator.Outcome.Accepted accepted -> {
                succeed(claims, accepted.finalOutput());
                if (eventStream) {
                    checkpoints.appendEvent(m, claims.surveyId(), claims.runId(), "FINAL_ANSWER",
                            Map.of("recommendation", String.valueOf(accepted.finalOutput().get("recommendation"))));
                }
                publishIfEnabled(claims, accepted.finalOutput());
                result.put("outcome", "SUCCEEDED");
                result.put("finalOutput", accepted.finalOutput());
            }
            case FinalAnswerValidator.Outcome.Retry retry -> {
                result.put("outcome", "RETRY");
                result.put("correction", jdbc.sql("""
                        SELECT consistency_feedback ->> 'message' FROM agent_turn WHERE merchant_id = :m AND id = :id
                        """).param("m", m).param("id", turnId).query(String.class).single());
            }
            case FinalAnswerValidator.Outcome.Rejected rejected -> {
                runs.failRun(m, claims.surveyId(), claims.runId(), claims.ticketId(), claims.leaseEpoch(),
                        rejected.reason());
                result.put("outcome", "FAILED");
                result.put("reason", rejected.reason());
            }
        }
        jdbc.sql("""
                UPDATE agent_turn SET final_outcome = CAST(:outcome AS jsonb) WHERE merchant_id = :m AND id = :id
                """).param("m", m).param("id", turnId).param("outcome", mapper.writeValueAsString(result)).update();
        return result;
    }

    private void publishIfEnabled(RunTokenClaims claims, Map<String, Object> output) {
        if (!publishResearchReport) {
            return;
        }
        UUID merchant = claims.merchantId();
        List<UUID> evidenceIds = new ArrayList<>();
        Object raw = output.get("evidenceIds");
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof UUID id) {
                    evidenceIds.add(id);
                } else if (item != null) {
                    try {
                        evidenceIds.add(UUID.fromString(item.toString()));
                    } catch (IllegalArgumentException ignored) {
                        // verified ids
                    }
                }
            }
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("recommendation", output.get("recommendation"));
        report.put("summary", output.get("summary"));
        report.put("evidenceIds", evidenceIds);
        report.put("promptVersion", specs.research().version());
        BusinessScope scope = BusinessScope.forRun(jdbc, merchant, claims.surveyId(), claims.ticketId(),
                claims.runId(), runs.actor(claims));
        UUID reportId = business.publishResearchReport(scope, report, evidenceIds).reportId();
        UUID revisionId = jdbc.sql("""
                SELECT revision_id FROM ticket_revision
                WHERE merchant_id = :m AND ticket_id = :t ORDER BY revision_id LIMIT 1
                """).param("m", merchant).param("t", claims.ticketId()).query(UUID.class).single();
        business.requestMerchantDecision(scope, reportId, revisionId, String.valueOf(output.get("recommendation")));
    }

    /** The stored outcome of {@code turnId}, if any and if the run is still at this token's epoch and worker. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> storedOutcome(RunTokenClaims claims, UUID turnId) {
        return jdbc.sql("""
                SELECT t.final_outcome::text FROM agent_turn t
                JOIN agent_run r ON r.merchant_id = t.merchant_id AND r.id = t.run_id
                WHERE t.merchant_id = :m AND t.run_id = :run AND t.id = :turn AND t.final_outcome IS NOT NULL
                  AND r.lease_epoch = :epoch AND r.lease_owner = :owner
                """).param("m", claims.merchantId()).param("run", claims.runId()).param("turn", turnId)
                .param("epoch", claims.leaseEpoch()).param("owner", claims.workerId()).query(String.class)
                .optional().map(text -> (Map<String, Object>) mapper.readValue(text, Map.class)).orElse(null);
    }

    /** Same terminal writes as AgentLoop.succeed, fenced on this worker's epoch. */
    private void succeed(RunTokenClaims claims, Map<String, Object> output) {
        UUID m = claims.merchantId();
        String out = mapper.writeValueAsString(output);
        int updated = jdbc.sql("""
                UPDATE agent_run SET status = 'SUCCEEDED', final_output_json = CAST(:out AS jsonb),
                       current_node = 'publish', version = version + 1, updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :run AND lease_epoch = :epoch AND status IN ('RUNNING','RECOVERING')
                """).param("m", m).param("run", claims.runId()).param("epoch", claims.leaseEpoch())
                .param("out", out).update();
        if (updated != 1) {
            throw ApiFailure.conflict("LEASE_FENCE", "Lease is no longer held by this worker");
        }
        jdbc.sql("""
                UPDATE agent_task SET status = 'SUCCEEDED', result_json = CAST(:out AS jsonb),
                       finished_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :id
                """).param("m", m).param("id", claims.taskId()).param("out", out).update();
        jdbc.sql("""
                UPDATE agent_run_attempt SET status = 'SUCCEEDED', updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = (SELECT attempt_id FROM agent_run WHERE merchant_id = :m AND id = :run)
                """).param("m", m).param("run", claims.runId()).update();
        jdbc.sql("""
                UPDATE assignment SET status = 'DONE', finished_at = clock_timestamp()
                WHERE merchant_id = :m AND id = (
                    SELECT assignment_id FROM agent_run_attempt a
                    JOIN agent_run r ON r.merchant_id = a.merchant_id AND r.attempt_id = a.id
                    WHERE r.merchant_id = :m AND r.id = :run)
                """).param("m", m).param("run", claims.runId()).update();
        jdbc.sql("""
                UPDATE ticket SET status = 'COMPLETED', version = version + 1, updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :t
                """).param("m", m).param("t", claims.ticketId()).update();
        checkpoints.append(m, claims.surveyId(), claims.runId(), "run-succeeded", "publish", "SUCCEEDED", output);
    }

    private static UUID turnId(JsonNode request) {
        try {
            return UUID.fromString(request == null ? "" : request.path("turnId").asText(""));
        } catch (IllegalArgumentException ex) {
            throw ApiFailure.invalid("turnId is required");
        }
    }

    /**
     * Contract 3.4: the run's RESPONSE_COMMITTED turns (all epochs) in order, each with the tool results recorded
     * so far. A call id without a result has not been executed yet; REQUESTED, FAILED and ABANDONED turns are left
     * out.
     */
    public Map<String, Object> transcript(String token, UUID runId) {
        RunTokenClaims claims = runs.verify(token, runId);
        runs.requireActive(claims);
        UUID m = claims.merchantId();
        Map<UUID, List<Map<String, Object>>> results = new HashMap<>();
        jdbc.sql("""
                SELECT DISTINCT ON (ti.id) ti.turn_id, ti.ordinal, ti.status, ti.result_json::text AS body,
                       d.remote_request_id
                FROM tool_invocation ti
                LEFT JOIN tool_dispatch_attempt d ON d.merchant_id = ti.merchant_id AND d.invocation_id = ti.id
                WHERE ti.merchant_id = :m AND ti.run_id = :run AND ti.status IN ('SUCCEEDED','FAILED_FINAL')
                  AND ti.result_json IS NOT NULL
                ORDER BY ti.id, d.attempt_no DESC
                """).param("m", m).param("run", claims.runId()).query((rs, i) -> {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("ordinal", rs.getInt("ordinal"));
                    r.put("callId", rs.getString("remote_request_id"));
                    r.put("status", rs.getString("status"));
                    r.put("result", mapper.readTree(rs.getString("body")));
                    results.computeIfAbsent(rs.getObject("turn_id", UUID.class), k -> new ArrayList<>()).add(r);
                    return r;
                }).list();

        List<Map<String, Object>> turns = jdbc.sql("""
                SELECT id, turn_no, response_content, tool_batch_json::text AS tools,
                       consistency_feedback ->> 'message' AS feedback
                FROM agent_turn
                WHERE merchant_id = :m AND run_id = :run AND status = 'RESPONSE_COMMITTED'
                ORDER BY turn_no
                """).param("m", m).param("run", claims.runId()).query((rs, i) -> {
                    UUID turnId = rs.getObject("id", UUID.class);
                    List<Map<String, Object>> calls = new ArrayList<>();
                    Map<Integer, String> callIds = new HashMap<>();
                    if (rs.getString("tools") != null) {
                        for (JsonNode call : mapper.readTree(rs.getString("tools"))) {
                            callIds.put(call.path("ordinal").asInt(), call.path("id").asText());
                            calls.add(Map.of("id", call.path("id").asText(), "name", call.path("name").asText(),
                                    "arguments", call.path("arguments").asText()));
                        }
                    }
                    List<Map<String, Object>> toolResults = new ArrayList<>();
                    for (Map<String, Object> r : results.getOrDefault(turnId, List.of()).stream()
                            .sorted((a, b) -> Integer.compare((Integer) a.get("ordinal"), (Integer) b.get("ordinal")))
                            .toList()) {
                        Map<String, Object> out = new LinkedHashMap<>();
                        Object callId = r.get("callId") != null ? r.get("callId") : callIds.get((Integer) r.get("ordinal"));
                        out.put("callId", callId);
                        out.put("status", r.get("status"));
                        out.put("result", r.get("result"));
                        toolResults.add(out);
                    }
                    Map<String, Object> assistant = new LinkedHashMap<>();
                    assistant.put("content", rs.getString("response_content"));
                    assistant.put("toolCalls", calls);
                    Map<String, Object> turn = new LinkedHashMap<>();
                    turn.put("turnNo", rs.getInt("turn_no"));
                    turn.put("turnId", turnId);
                    turn.put("assistant", assistant);
                    turn.put("toolResults", toolResults);
                    turn.put("consistencyFeedback", rs.getString("feedback"));
                    return turn;
                }).list();
        return Map.of("turns", turns);
    }
}
