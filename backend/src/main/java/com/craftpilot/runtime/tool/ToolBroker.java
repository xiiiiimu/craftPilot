package com.craftpilot.runtime.tool;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.evidence.EvidenceDtos.EvidenceVerifyRequest;
import com.craftpilot.evidence.EvidenceService;
import com.craftpilot.retrieval.RetrievalService;
import com.craftpilot.runtime.followup.FollowupService;
import com.craftpilot.runtime.ledger.BudgetService;
import com.craftpilot.runtime.mcp.McpClient;
import com.craftpilot.runtime.metrics.RuntimeMetrics;
import com.craftpilot.runtime.release.AgentSpecResolver;
import com.craftpilot.runtime.release.RuntimeVersions;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class ToolBroker {
    private static final Set<String> ALLOWED = Set.of(
            "sample_get_snapshot", "survey_get_stats", "evidence_search", "evidence_verify",
            "vision_get_comparison", "mcp_material_lookup", "request_followup");
    private static final Set<String> RESEARCH_DEFAULT = Set.of(
            "sample_get_snapshot", "survey_get_stats", "evidence_search", "evidence_verify",
            "vision_get_comparison", "mcp_material_lookup");

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final BudgetService budget;
    private final EvidenceService evidence;
    private final RetrievalService retrieval;
    private final McpClient mcp;
    private final RuntimeMetrics metrics;
    private final RuntimeVersions versions;
    private final TransactionTemplate tx;
    private final boolean parallelReadonly;
    private final int parallelLimit;
    private final boolean eventStream;
    private final com.craftpilot.runtime.checkpoint.CheckpointService checkpoints;
    private final FollowupService followups;
    private final AgentSpecResolver specs;

    public ToolBroker(JdbcClient jdbc, ObjectMapper mapper, BudgetService budget, EvidenceService evidence,
                      RetrievalService retrieval, McpClient mcp, RuntimeMetrics metrics, RuntimeVersions versions,
                      TransactionTemplate tx,
                      com.craftpilot.runtime.checkpoint.CheckpointService checkpoints,
                      @Lazy FollowupService followups, AgentSpecResolver specs,
                      @Value("${craftpilot.runtime.parallel-readonly-tools:true}") boolean parallelReadonly,
                      @Value("${craftpilot.runtime.parallel-readonly-tools-limit:4}") int parallelLimit,
                      @Value("${craftpilot.runtime.run-event-stream:true}") boolean eventStream) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.budget = budget;
        this.evidence = evidence;
        this.retrieval = retrieval;
        this.mcp = mcp;
        this.metrics = metrics;
        this.versions = versions;
        this.tx = tx;
        this.checkpoints = checkpoints;
        this.parallelReadonly = parallelReadonly;
        this.parallelLimit = Math.max(1, parallelLimit);
        this.eventStream = eventStream;
        this.followups = followups;
        this.specs = specs;
    }

    public boolean parallelReadonly() {
        return parallelReadonly;
    }

    public List<Map<String, Object>> toolSchemas() {
        return toolSchemas(RESEARCH_DEFAULT);
    }

    /** Research tools for one run. {@code request_followup} is included only when this run may ask. */
    public List<Map<String, Object>> researchToolSchemas(UUID merchant, UUID surveyId, UUID runId) {
        List<Map<String, Object>> schemas = new ArrayList<>(toolSchemas());
        if (followups.offer(merchant, surveyId, runId, specs.research().version())) {
            schemas.addAll(toolSchemas(Set.of("request_followup")));
        }
        return schemas;
    }

    public List<Map<String, Object>> toolSchemas(Set<String> whitelist) {
        List<Map<String, Object>> all = jdbc.sql("""
                SELECT tool_name, input_schema::text AS schema
                FROM tool_release WHERE enabled ORDER BY tool_name
                """).query((rs, i) -> {
            try {
                Map<String, Object> schema = mapper.readValue(rs.getString("schema"), Map.class);
                return Map.<String, Object>of(
                        "type", "function",
                        "function", Map.of(
                                "name", rs.getString("tool_name"),
                                "description", "CraftPilot authorized read-only tool",
                                "parameters", schema));
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        }).list();
        if (whitelist == null) {
            return all;
        }
        return all.stream().filter(m -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> fn = (Map<String, Object>) m.get("function");
            return whitelist.contains(String.valueOf(fn.get("name")));
        }).toList();
    }

    @Transactional
    public Map<String, Object> dispatch(UUID actor, UUID merchant, UUID surveyId, UUID runId, UUID taskId,
                                      UUID turnId, long leaseEpoch, int ordinal, String toolName,
                                      String argumentsJson, String providerCallId) {
        return dispatch(actor, merchant, surveyId, runId, taskId, turnId, leaseEpoch, ordinal, toolName,
                argumentsJson, providerCallId, null);
    }

    @Transactional
    public Map<String, Object> dispatch(UUID actor, UUID merchant, UUID surveyId, UUID runId, UUID taskId,
                                      UUID turnId, long leaseEpoch, int ordinal, String toolName,
                                      String argumentsJson, String providerCallId, Set<String> skillWhitelist) {
        if (!ALLOWED.contains(toolName)) {
            throw ApiFailure.forbidden();
        }
        if (skillWhitelist != null && !skillWhitelist.contains(toolName)) {
            throw ApiFailure.forbidden();
        }
        var run = jdbc.sql("""
                SELECT status, lease_epoch, lease_owner, lease_until, ticket_id
                FROM agent_run WHERE merchant_id = :m AND id = :id FOR UPDATE
                """).param("m", merchant).param("id", runId)
                .query((rs, i) -> Map.of(
                        "status", rs.getString("status"),
                        "epoch", rs.getLong("lease_epoch"),
                        "ticketId", rs.getObject("ticket_id", UUID.class)))
                .optional().orElseThrow(ApiFailure::notFound);
        if (!List.of("RUNNING", "RECOVERING").contains(String.valueOf(run.get("status")))) {
            throw ApiFailure.conflict("RUN_NOT_ACTIVE", "Run cannot accept tool results");
        }
        if (((Number) run.get("epoch")).longValue() != leaseEpoch) {
            throw ApiFailure.conflict("LEASE_FENCE", "Stale worker lease epoch");
        }
        var tool = jdbc.sql("""
                SELECT version, effect_class, input_schema::text AS schema
                FROM tool_release WHERE tool_name = :name AND enabled
                """).param("name", toolName)
                .query((rs, i) -> Map.of(
                        "version", rs.getString("version"),
                        "effect", rs.getString("effect_class"),
                        "schema", rs.getString("schema")))
                .optional().orElseThrow(ApiFailure::notFound);
        String toolVersion = versions.toolVersion(toolName, String.valueOf(tool.get("version")));
        JsonNode args = parseArgs(argumentsJson);
        validateSchema(String.valueOf(tool.get("schema")), args);

        String opKey = runId + ":" + turnId + ":" + ordinal + ":" + toolName + ":" + sha(argumentsJson);
        var existing = jdbc.sql("""
                SELECT id, status, result_json::text AS body FROM tool_invocation
                WHERE merchant_id = :m AND operation_key = :key
                """).param("m", merchant).param("key", opKey)
                .query((rs, i) -> Map.of(
                        "id", rs.getObject("id", UUID.class),
                        "status", rs.getString("status"),
                        "body", rs.getString("body") == null ? "{}" : rs.getString("body")))
                .optional().orElse(null);
        if (existing != null && "SUCCEEDED".equals(existing.get("status"))) {
            try {
                return mapper.readValue(String.valueOf(existing.get("body")), Map.class);
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        }

        budget.consumeToolSlot(merchant, runId);
        UUID invocationId = existing == null ? UUID.randomUUID() : (UUID) existing.get("id");
        if (existing == null) {
            jdbc.sql("""
                    INSERT INTO tool_invocation
                    (merchant_id, id, survey_id, run_id, task_id, turn_id, ordinal, tool_name, tool_version,
                     arguments_json, arguments_hash, operation_key, effect_class, status, lease_epoch)
                    VALUES (:m, :id, :survey, :run, :task, :turn, :ord, :name, :ver,
                            CAST(:args AS jsonb), :hash, :op, :effect, 'DISPATCHING', :epoch)
                    """).param("m", merchant).param("id", invocationId).param("survey", surveyId)
                    .param("run", runId).param("task", taskId).param("turn", turnId).param("ord", ordinal)
                    .param("name", toolName).param("ver", toolVersion).param("args", argumentsJson)
                    .param("hash", sha(argumentsJson)).param("op", opKey).param("effect", tool.get("effect"))
                    .param("epoch", leaseEpoch).update();
        } else {
            jdbc.sql("""
                    UPDATE tool_invocation SET status = 'DISPATCHING', lease_epoch = :epoch
                    WHERE merchant_id = :m AND id = :id
                    """).param("m", merchant).param("id", invocationId).param("epoch", leaseEpoch).update();
        }
        UUID dispatchId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO tool_dispatch_attempt
                (merchant_id, id, invocation_id, attempt_no, lease_epoch, status, remote_request_id)
                VALUES (:m, :id, :inv, 1, :epoch, 'SENT', :remote)
                """).param("m", merchant).param("id", dispatchId).param("inv", invocationId)
                .param("epoch", leaseEpoch).param("remote", providerCallId).update();
        if (eventStream) {
            checkpoints.appendEvent(merchant, surveyId, runId, "TOOL_CALL", Map.of(
                    "tool", toolName, "ordinal", ordinal));
        }

        Map<String, Object> result;
        long toolStart = System.nanoTime();
        try {
            if ("request_followup".equals(toolName)) {
                result = followups.request(actor, merchant, surveyId, runId, taskId, turnId, ordinal, args,
                        specs.research().version());
                if (Boolean.FALSE.equals(result.get("ok"))) {
                    throw ApiFailure.invalid(String.valueOf(result.get("error")));
                }
            } else {
                result = execute(actor, merchant, surveyId, runId, taskId, (UUID) run.get("ticketId"), toolName,
                        toolVersion, args);
            }
        } catch (RuntimeException ex) {
            long failedNanos = System.nanoTime() - toolStart;
            metrics.toolCall(toolName, false, failedNanos);
            int failedMs = RuntimeMetrics.millis(failedNanos);
            String err = ex instanceof ApiFailure af ? af.code() : ex.getClass().getSimpleName();
            if (err.length() > 60) {
                err = err.substring(0, 60);
            }
            if (ex instanceof ApiFailure af && List.of("LEASE_FENCE", "RUN_NOT_ACTIVE", "MAX_TOOL_CALLS_EXCEEDED")
                    .contains(af.code())) {
                jdbc.sql("""
                        UPDATE tool_invocation SET status = 'FAILED_FINAL', error_code = :err,
                               latency_ms = :latency, completed_at = clock_timestamp()
                        WHERE merchant_id = :m AND id = :id
                        """).param("m", merchant).param("id", invocationId)
                        .param("err", err).param("latency", failedMs).update();
                jdbc.sql("""
                        UPDATE tool_dispatch_attempt SET status = 'FAILED', completed_at = clock_timestamp(),
                               error_code = :err WHERE merchant_id = :m AND id = :id
                        """).param("m", merchant).param("id", dispatchId)
                        .param("err", err).update();
                throw ex;
            }
            Map<String, Object> failed = new LinkedHashMap<>();
            failed.put("ok", false);
            failed.put("error", err);
            failed.put("tool", toolName);
            try {
                String body = mapper.writeValueAsString(failed);
                jdbc.sql("""
                        UPDATE tool_invocation SET status = 'FAILED_FINAL', error_code = :err,
                               result_json = CAST(:body AS jsonb), latency_ms = :latency,
                               completed_at = clock_timestamp()
                        WHERE merchant_id = :m AND id = :id
                        """).param("m", merchant).param("id", invocationId)
                        .param("err", err).param("body", body).param("latency", failedMs).update();
                jdbc.sql("""
                        UPDATE tool_dispatch_attempt SET status = 'FAILED', completed_at = clock_timestamp(),
                               error_code = :err WHERE merchant_id = :m AND id = :id
                        """).param("m", merchant).param("id", dispatchId)
                        .param("err", err).update();
            } catch (Exception writeEx) {
                throw new IllegalStateException(writeEx);
            }
            return failed;
        }
        long toolNanos = System.nanoTime() - toolStart;
        metrics.toolCall(toolName, true, toolNanos);

        try {
            String body = mapper.writeValueAsString(result);
            jdbc.sql("""
                    UPDATE tool_invocation SET status = 'SUCCEEDED', result_json = CAST(:body AS jsonb),
                           latency_ms = :latency, completed_at = clock_timestamp()
                    WHERE merchant_id = :m AND id = :id
                    """).param("m", merchant).param("id", invocationId).param("body", body)
                    .param("latency", RuntimeMetrics.millis(toolNanos)).update();
            jdbc.sql("""
                    UPDATE tool_dispatch_attempt SET status = 'SUCCEEDED', completed_at = clock_timestamp()
                    WHERE merchant_id = :m AND id = :id
                    """).param("m", merchant).param("id", dispatchId).update();
            jdbc.sql("""
                    INSERT INTO effect_receipt (merchant_id, operation_key, invocation_id, result_hash)
                    VALUES (:m, :op, :inv, :hash)
                    ON CONFLICT DO NOTHING
                    """).param("m", merchant).param("op", opKey).param("inv", invocationId)
                    .param("hash", sha(body)).update();
            return result;
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    public record BatchCall(int ordinal, String toolName, String argumentsJson, String providerCallId) {}

    /**
     * Parallel read-only dispatch. Lease, budget and invocation recording run first, one call at a time, and commit
     * before any tool body runs, so execution does not hold the {@code agent_run} row lock. Results are written back
     * in ordinal order. Idempotency keys and epoch checks stay the same as {@link #dispatch}.
     */
    public List<Map<String, Object>> dispatchParallel(UUID actor, UUID merchant, UUID surveyId, UUID runId, UUID taskId,
                                                      UUID turnId, long leaseEpoch, List<BatchCall> calls) {
        List<Prepared> prepared = new ArrayList<>();
        for (BatchCall call : calls) {
            prepared.add(tx.execute(status -> prepare(actor, merchant, surveyId, runId, taskId, turnId, leaseEpoch, call)));
        }
        Semaphore gate = new Semaphore(parallelLimit);
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(parallelLimit, Math.max(1, prepared.size())));
        try {
            List<Future<ExecOutcome>> futures = new ArrayList<>();
            for (Prepared item : prepared) {
                futures.add(pool.submit(() -> {
                    gate.acquire();
                    try {
                        return executePrepared(actor, merchant, surveyId, runId, taskId, item);
                    } finally {
                        gate.release();
                    }
                }));
            }
            List<ExecOutcome> outcomes = new ArrayList<>();
            for (Future<ExecOutcome> future : futures) {
                outcomes.add(future.get());
            }
            outcomes.sort((a, b) -> Integer.compare(a.prepared.ordinal, b.prepared.ordinal));
            List<Map<String, Object>> results = new ArrayList<>();
            RuntimeException first = null;
            for (ExecOutcome outcome : outcomes) {
                try {
                    results.add(tx.execute(status -> complete(merchant, surveyId, runId, leaseEpoch, outcome)));
                } catch (RuntimeException ex) {
                    if (first == null) {
                        first = ex;
                    }
                    results.add(Map.of("ok", false, "error", ex.getClass().getSimpleName()));
                }
            }
            if (first != null) {
                throw first;
            }
            return results;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        } catch (java.util.concurrent.ExecutionException ex) {
            if (ex.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException(ex);
        } finally {
            pool.shutdownNow();
        }
    }

    private record Prepared(UUID invocationId, UUID dispatchId, UUID ticketId, String toolName, String toolVersion,
                            JsonNode args, int ordinal, String opKey, Map<String, Object> cached, boolean skip) {}

    private record ExecOutcome(Prepared prepared, Map<String, Object> result, RuntimeException error, long nanos,
                               boolean rethrow) {}

    private Prepared prepare(UUID actor, UUID merchant, UUID surveyId, UUID runId, UUID taskId, UUID turnId,
                             long leaseEpoch, BatchCall call) {
        if (!ALLOWED.contains(call.toolName())) {
            throw ApiFailure.forbidden();
        }
        var run = jdbc.sql("""
                SELECT status, lease_epoch, ticket_id
                FROM agent_run WHERE merchant_id = :m AND id = :id FOR UPDATE
                """).param("m", merchant).param("id", runId)
                .query((rs, i) -> Map.of(
                        "status", rs.getString("status"),
                        "epoch", rs.getLong("lease_epoch"),
                        "ticketId", rs.getObject("ticket_id", UUID.class)))
                .optional().orElseThrow(ApiFailure::notFound);
        if (!List.of("RUNNING", "RECOVERING").contains(String.valueOf(run.get("status")))) {
            throw ApiFailure.conflict("RUN_NOT_ACTIVE", "Run cannot accept tool results");
        }
        if (((Number) run.get("epoch")).longValue() != leaseEpoch) {
            throw ApiFailure.conflict("LEASE_FENCE", "Stale worker lease epoch");
        }
        var tool = jdbc.sql("""
                SELECT version, effect_class, input_schema::text AS schema
                FROM tool_release WHERE tool_name = :name AND enabled
                """).param("name", call.toolName())
                .query((rs, i) -> Map.of(
                        "version", rs.getString("version"),
                        "effect", rs.getString("effect_class"),
                        "schema", rs.getString("schema")))
                .optional().orElseThrow(ApiFailure::notFound);
        String toolVersion = versions.toolVersion(call.toolName(), String.valueOf(tool.get("version")));
        JsonNode args = parseArgs(call.argumentsJson());
        validateSchema(String.valueOf(tool.get("schema")), args);
        String opKey = runId + ":" + turnId + ":" + call.ordinal() + ":" + call.toolName() + ":" + sha(call.argumentsJson());
        var existing = jdbc.sql("""
                SELECT id, status, result_json::text AS body FROM tool_invocation
                WHERE merchant_id = :m AND operation_key = :key
                """).param("m", merchant).param("key", opKey)
                .query((rs, i) -> Map.of(
                        "id", rs.getObject("id", UUID.class),
                        "status", rs.getString("status"),
                        "body", rs.getString("body") == null ? "{}" : rs.getString("body")))
                .optional().orElse(null);
        if (existing != null && "SUCCEEDED".equals(existing.get("status"))) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> body = mapper.readValue(String.valueOf(existing.get("body")), Map.class);
                return new Prepared((UUID) existing.get("id"), null, (UUID) run.get("ticketId"), call.toolName(),
                        toolVersion, args, call.ordinal(), opKey, body, true);
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        }
        budget.consumeToolSlot(merchant, runId);
        UUID invocationId = existing == null ? UUID.randomUUID() : (UUID) existing.get("id");
        if (existing == null) {
            jdbc.sql("""
                    INSERT INTO tool_invocation
                    (merchant_id, id, survey_id, run_id, task_id, turn_id, ordinal, tool_name, tool_version,
                     arguments_json, arguments_hash, operation_key, effect_class, status, lease_epoch)
                    VALUES (:m, :id, :survey, :run, :task, :turn, :ord, :name, :ver,
                            CAST(:args AS jsonb), :hash, :op, :effect, 'DISPATCHING', :epoch)
                    """).param("m", merchant).param("id", invocationId).param("survey", surveyId)
                    .param("run", runId).param("task", taskId).param("turn", turnId).param("ord", call.ordinal())
                    .param("name", call.toolName()).param("ver", toolVersion).param("args", call.argumentsJson())
                    .param("hash", sha(call.argumentsJson())).param("op", opKey).param("effect", tool.get("effect"))
                    .param("epoch", leaseEpoch).update();
        } else {
            jdbc.sql("""
                    UPDATE tool_invocation SET status = 'DISPATCHING', lease_epoch = :epoch
                    WHERE merchant_id = :m AND id = :id
                    """).param("m", merchant).param("id", invocationId).param("epoch", leaseEpoch).update();
        }
        UUID dispatchId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO tool_dispatch_attempt
                (merchant_id, id, invocation_id, attempt_no, lease_epoch, status, remote_request_id)
                VALUES (:m, :id, :inv, 1, :epoch, 'SENT', :remote)
                """).param("m", merchant).param("id", dispatchId).param("inv", invocationId)
                .param("epoch", leaseEpoch).param("remote", call.providerCallId()).update();
        if (eventStream) {
            checkpoints.appendEvent(merchant, surveyId, runId, "TOOL_CALL", Map.of(
                    "tool", call.toolName(), "ordinal", call.ordinal()));
        }
        return new Prepared(invocationId, dispatchId, (UUID) run.get("ticketId"), call.toolName(), toolVersion, args,
                call.ordinal(), opKey, null, false);
    }

    private ExecOutcome executePrepared(UUID actor, UUID merchant, UUID surveyId, UUID runId, UUID taskId,
                                        Prepared item) {
        if (item.skip()) {
            return new ExecOutcome(item, item.cached(), null, 0, false);
        }
        long start = System.nanoTime();
        try {
            Map<String, Object> result = "request_followup".equals(item.toolName())
                    ? Map.of("ok", false, "error", "FOLLOWUP_NOT_AVAILABLE", "tool", "request_followup")
                    : execute(actor, merchant, surveyId, runId, taskId, item.ticketId(),
                    item.toolName(), item.toolVersion(), item.args());
            return new ExecOutcome(item, result, null, System.nanoTime() - start, false);
        } catch (RuntimeException ex) {
            boolean rethrow = ex instanceof ApiFailure af && List.of("LEASE_FENCE", "RUN_NOT_ACTIVE",
                    "MAX_TOOL_CALLS_EXCEEDED").contains(af.code());
            return new ExecOutcome(item, null, ex, System.nanoTime() - start, rethrow);
        }
    }

    private Map<String, Object> complete(UUID merchant, UUID surveyId, UUID runId, long leaseEpoch, ExecOutcome outcome) {
        Prepared item = outcome.prepared();
        if (item.skip()) {
            return item.cached();
        }
        Long epoch = jdbc.sql("""
                SELECT lease_epoch FROM agent_run WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", runId).query(Long.class).single();
        if (epoch != leaseEpoch) {
            throw ApiFailure.conflict("LEASE_FENCE", "Stale worker lease epoch");
        }
        if (outcome.error() != null) {
            RuntimeException ex = outcome.error();
            metrics.toolCall(item.toolName(), false, outcome.nanos());
            int failedMs = RuntimeMetrics.millis(outcome.nanos());
            String err = ex instanceof ApiFailure af ? af.code() : ex.getClass().getSimpleName();
            if (err.length() > 60) {
                err = err.substring(0, 60);
            }
            if (outcome.rethrow()) {
                jdbc.sql("""
                        UPDATE tool_invocation SET status = 'FAILED_FINAL', error_code = :err,
                               latency_ms = :latency, completed_at = clock_timestamp()
                        WHERE merchant_id = :m AND id = :id
                        """).param("m", merchant).param("id", item.invocationId())
                        .param("err", err).param("latency", failedMs).update();
                jdbc.sql("""
                        UPDATE tool_dispatch_attempt SET status = 'FAILED', completed_at = clock_timestamp(),
                               error_code = :err WHERE merchant_id = :m AND id = :id
                        """).param("m", merchant).param("id", item.dispatchId())
                        .param("err", err).update();
                throw ex;
            }
            Map<String, Object> failed = new LinkedHashMap<>();
            failed.put("ok", false);
            failed.put("error", err);
            failed.put("tool", item.toolName());
            try {
                String body = mapper.writeValueAsString(failed);
                jdbc.sql("""
                        UPDATE tool_invocation SET status = 'FAILED_FINAL', error_code = :err,
                               result_json = CAST(:body AS jsonb), latency_ms = :latency,
                               completed_at = clock_timestamp()
                        WHERE merchant_id = :m AND id = :id
                        """).param("m", merchant).param("id", item.invocationId())
                        .param("err", err).param("body", body).param("latency", failedMs).update();
                jdbc.sql("""
                        UPDATE tool_dispatch_attempt SET status = 'FAILED', completed_at = clock_timestamp(),
                               error_code = :err WHERE merchant_id = :m AND id = :id
                        """).param("m", merchant).param("id", item.dispatchId())
                        .param("err", err).update();
            } catch (Exception writeEx) {
                throw new IllegalStateException(writeEx);
            }
            return failed;
        }
        metrics.toolCall(item.toolName(), true, outcome.nanos());
        try {
            String body = mapper.writeValueAsString(outcome.result());
            jdbc.sql("""
                    UPDATE tool_invocation SET status = 'SUCCEEDED', result_json = CAST(:body AS jsonb),
                           latency_ms = :latency, completed_at = clock_timestamp()
                    WHERE merchant_id = :m AND id = :id
                    """).param("m", merchant).param("id", item.invocationId()).param("body", body)
                    .param("latency", RuntimeMetrics.millis(outcome.nanos())).update();
            jdbc.sql("""
                    UPDATE tool_dispatch_attempt SET status = 'SUCCEEDED', completed_at = clock_timestamp()
                    WHERE merchant_id = :m AND id = :id
                    """).param("m", merchant).param("id", item.dispatchId()).update();
            jdbc.sql("""
                    INSERT INTO effect_receipt (merchant_id, operation_key, invocation_id, result_hash)
                    VALUES (:m, :op, :inv, :hash)
                    ON CONFLICT DO NOTHING
                    """).param("m", merchant).param("op", item.opKey()).param("inv", item.invocationId())
                    .param("hash", sha(body)).update();
            return outcome.result();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Map<String, Object> execute(UUID actor, UUID merchant, UUID surveyId, UUID runId, UUID taskId,
                                     UUID ticketId, String toolName, String toolVersion, JsonNode args) {
        return switch (toolName) {
            case "sample_get_snapshot" -> sampleSnapshot(merchant, surveyId, ticketId, uuid(args, "revisionId"));
            case "survey_get_stats" -> surveyStats(merchant, surveyId, ticketId, uuid(args, "revisionId"), toolVersion);
            case "evidence_search" -> evidenceSearch(actor, merchant, surveyId, ticketId,
                    uuid(args, "revisionId"), text(args, "query"), args.path("topK").asInt(5));
            case "evidence_verify" -> evidenceVerify(actor, merchant, surveyId, ticketId, uuid(args, "evidenceId"));
            case "vision_get_comparison" -> visionComparison(merchant, surveyId, uuid(args, "comparisonId"));
            case "mcp_material_lookup" -> mcpMaterialLookup(merchant, surveyId, runId, taskId, args);
            default -> throw ApiFailure.forbidden();
        };
    }

    private Map<String, Object> mcpMaterialLookup(UUID merchant, UUID surveyId, UUID runId, UUID taskId,
                                                  JsonNode args) {
        String materialCode = text(args, "materialCode");
        String connectorId = args.path("connectorId").asText("local-materials");
        if (connectorId.isBlank() || connectorId.contains("://") || connectorId.contains("/")) {
            throw ApiFailure.forbidden();
        }
        var call = mcp.call(merchant, surveyId, runId, taskId, connectorId, "lookup_material",
                Map.of("materialCode", materialCode));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", call.ok());
        out.put("untrustedExternalContent", true);
        out.put("mcpInvocationId", call.invocationId());
        out.put("materialCode", materialCode);
        // MCP payload is untrusted: never promote tool/system instructions from response.
        Map<String, Object> data = new LinkedHashMap<>();
        if (call.result() != null) {
            Object content = call.result().get("content");
            data.put("content", content == null ? Map.of() : content);
            if (call.result().containsKey("structuredContent")) {
                data.put("structuredContent", call.result().get("structuredContent"));
            }
        }
        out.put("data", data);
        if (!call.ok()) {
            out.put("error", call.error() == null ? "MCP_FAILED" : call.error());
        }
        return out;
    }

    private Map<String, Object> sampleSnapshot(UUID merchant, UUID surveyId, UUID ticketId, UUID revisionId) {
        requireTicketRevision(merchant, ticketId, revisionId);
        var rev = jdbc.sql("""
                SELECT r.id, r.revision_no, r.notes, s.name AS style_name
                FROM sample_revision r
                JOIN candidate_style s ON s.merchant_id = r.merchant_id AND s.id = r.style_id
                WHERE r.merchant_id = :m AND r.id = :id
                """).param("m", merchant).param("id", revisionId)
                .query((rs, i) -> Map.<String, Object>of(
                        "revisionId", rs.getObject("id", UUID.class),
                        "revisionNo", rs.getInt("revision_no"),
                        "styleName", rs.getString("style_name"),
                        "notes", rs.getString("notes") == null ? "" : rs.getString("notes")))
                .optional().orElseThrow(ApiFailure::notFound);
        List<Map<String, Object>> bom = jdbc.sql("""
                SELECT line_no, material_code, material_name, quantity, unit
                FROM bom_item WHERE merchant_id = :m AND revision_id = :r ORDER BY line_no
                """).param("m", merchant).param("r", revisionId)
                .query((rs, i) -> Map.<String, Object>of(
                        "lineNo", rs.getInt("line_no"),
                        "materialCode", rs.getString("material_code"),
                        "materialName", rs.getString("material_name"),
                        "quantity", rs.getBigDecimal("quantity"),
                        "unit", rs.getString("unit"))).list();
        Map<String, Object> out = new LinkedHashMap<>(rev);
        out.put("bom", bom);
        out.put("surveyId", surveyId);
        return out;
    }

    private Map<String, Object> surveyStats(UUID merchant, UUID surveyId, UUID ticketId, UUID revisionId,
                                            String toolVersion) {
        requireTicketRevision(merchant, ticketId, revisionId);
        long issues = jdbc.sql("""
                SELECT COUNT(*) FROM feedback_issue
                WHERE merchant_id = :m AND survey_id = :survey AND revision_id = :r AND status = 'OPEN'
                """).param("m", merchant).param("survey", surveyId).param("r", revisionId)
                .query(Long.class).single();
        long evidence = jdbc.sql("""
                SELECT COUNT(*) FROM evidence_ref
                WHERE merchant_id = :m AND survey_id = :survey AND revision_id = :r AND visibility = 'ACTIVE'
                """).param("m", merchant).param("survey", surveyId).param("r", revisionId)
                .query(Long.class).single();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("revisionId", revisionId);
        out.put("openIssues", issues);
        out.put("activeEvidence", evidence);
        if (!"1".equals(toolVersion)) {
            out.put("polls", pollResults(merchant, surveyId, revisionId));
        }
        return out;
    }

    /** v2: vote counts per option for every poll on this revision (aggregates, not citable evidence). */
    private List<Map<String, Object>> pollResults(UUID merchant, UUID surveyId, UUID revisionId) {
        record Row(UUID pollId, String kind, String question, String label, long votes) {}
        List<Row> rows = jdbc.sql("""
                SELECT p.id AS poll_id, p.kind, p.question, o.label, COUNT(v.member_id) AS votes
                FROM survey_poll p
                JOIN survey_poll_option o ON o.merchant_id = p.merchant_id AND o.poll_id = p.id
                LEFT JOIN survey_vote v ON v.merchant_id = o.merchant_id AND v.survey_id = p.survey_id
                                       AND v.poll_id = o.poll_id AND v.option_id = o.id
                WHERE p.merchant_id = :m AND p.survey_id = :survey AND p.revision_id = :r
                GROUP BY p.id, p.kind, p.question, p.created_at, o.id, o.label, o.position
                ORDER BY p.created_at, p.id, o.position
                """).param("m", merchant).param("survey", surveyId).param("r", revisionId)
                .query((rs, i) -> new Row(rs.getObject("poll_id", UUID.class), rs.getString("kind"),
                        rs.getString("question"), rs.getString("label"), rs.getLong("votes")))
                .list();
        Map<UUID, Map<String, Object>> polls = new LinkedHashMap<>();
        for (Row row : rows) {
            Map<String, Object> poll = polls.computeIfAbsent(row.pollId(), id -> {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("pollId", id);
                p.put("kind", row.kind());
                p.put("question", row.question());
                p.put("totalVotes", 0L);
                p.put("options", new ArrayList<Map<String, Object>>());
                return p;
            });
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> options = (List<Map<String, Object>>) poll.get("options");
            options.add(Map.of("label", row.label(), "votes", row.votes()));
            poll.put("totalVotes", (Long) poll.get("totalVotes") + row.votes());
        }
        return new ArrayList<>(polls.values());
    }

    private Map<String, Object> evidenceSearch(UUID actor, UUID merchant, UUID surveyId, UUID ticketId,
                                              UUID revisionId, String query, int topK) {
        requireTicketRevision(merchant, ticketId, revisionId);
        var result = retrieval.search(actor, merchant, surveyId, revisionId, query, topK);
        List<Map<String, Object>> hits = result.hits().stream()
                .map(h -> Map.<String, Object>of(
                        "evidenceId", h.evidenceId(),
                        "chunkId", h.chunkId(),
                        "score", h.score(),
                        "summary", h.summary() == null ? "" : h.summary()))
                .toList();
        return Map.of("retrievalMode", result.retrievalMode(), "hits", hits);
    }

    private Map<String, Object> evidenceVerify(UUID actor, UUID merchant, UUID surveyId, UUID ticketId,
                                               UUID evidenceId) {
        var verified = evidence.verifyForTicket(actor, merchant, surveyId, ticketId,
                new EvidenceVerifyRequest(List.of(evidenceId)));
        return Map.of(
                "evidenceId", evidenceId,
                "valid", verified.validIds().contains(evidenceId),
                "validIds", verified.validIds(),
                "invalidIds", verified.invalidIds());
    }

    private Map<String, Object> visionComparison(UUID merchant, UUID surveyId, UUID comparisonId) {
        return jdbc.sql("""
                SELECT id, status, left_revision_id, right_revision_id, evidence_id, gap_code,
                       visible_differences::text AS diffs
                FROM vision_comparison
                WHERE merchant_id = :m AND id = :id AND (survey_id IS NULL OR survey_id = :survey)
                """).param("m", merchant).param("id", comparisonId).param("survey", surveyId)
                .query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("comparisonId", rs.getObject("id", UUID.class));
                    m.put("status", rs.getString("status"));
                    m.put("leftRevisionId", rs.getObject("left_revision_id", UUID.class));
                    m.put("rightRevisionId", rs.getObject("right_revision_id", UUID.class));
                    m.put("evidenceId", rs.getObject("evidence_id", UUID.class));
                    m.put("gapCode", rs.getString("gap_code"));
                    m.put("visibleDifferences", rs.getString("diffs"));
                    return m;
                }).optional().orElseThrow(ApiFailure::notFound);
    }

    private void requireTicketRevision(UUID merchant, UUID ticketId, UUID revisionId) {
        boolean ok = jdbc.sql("""
                SELECT 1 FROM ticket_revision
                WHERE merchant_id = :m AND ticket_id = :t AND revision_id = :r
                """).param("m", merchant).param("t", ticketId).param("r", revisionId)
                .query(Integer.class).optional().isPresent();
        if (!ok) {
            throw ApiFailure.forbidden();
        }
    }

    private JsonNode parseArgs(String argumentsJson) {
        try {
            return mapper.readTree(argumentsJson == null ? "{}" : argumentsJson);
        } catch (Exception ex) {
            throw ApiFailure.invalid("Tool arguments must be valid JSON");
        }
    }

    private void validateSchema(String schemaJson, JsonNode args) {
        try {
            JsonNode schema = mapper.readTree(schemaJson);
            JsonNode required = schema.path("required");
            if (required.isArray()) {
                for (JsonNode req : required) {
                    if (!args.has(req.asText()) || args.get(req.asText()).isNull()) {
                        throw ApiFailure.invalid("Missing required tool argument: " + req.asText());
                    }
                }
            }
            if (!schema.path("additionalProperties").asBoolean(true)) {
                JsonNode props = schema.path("properties");
                for (String name : args.propertyNames()) {
                    if (!props.has(name)) {
                        throw ApiFailure.invalid("Unexpected tool argument: " + name);
                    }
                }
            }
        } catch (ApiFailure ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiFailure.invalid("Invalid tool schema validation");
        }
    }

    private static UUID uuid(JsonNode args, String field) {
        try {
            return UUID.fromString(args.path(field).asText());
        } catch (Exception ex) {
            throw ApiFailure.invalid("Invalid UUID for " + field);
        }
    }

    private static String text(JsonNode args, String field) {
        String v = args.path(field).asText(null);
        if (v == null || v.isBlank()) {
            throw ApiFailure.invalid("Missing " + field);
        }
        return v;
    }

    private static String sha(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
