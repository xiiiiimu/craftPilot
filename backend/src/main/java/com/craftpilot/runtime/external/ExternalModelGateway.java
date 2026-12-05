package com.craftpilot.runtime.external;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.runtime.checkpoint.CheckpointService;
import com.craftpilot.runtime.context.ContextBuilder;
import com.craftpilot.runtime.context.TokenEstimator;
import com.craftpilot.runtime.ledger.BudgetService;
import com.craftpilot.runtime.metrics.RuntimeMetrics;
import com.craftpilot.runtime.model.ChatModelGateway;
import com.craftpilot.runtime.model.ChatModelGateway.InferResult;
import com.craftpilot.runtime.model.ChatModelGateway.ToolCall;
import com.craftpilot.runtime.release.AgentSpecResolver;
import com.craftpilot.runtime.tool.ToolBroker;
import com.craftpilot.runtime.workflow.AgentLoop;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Model gateway for external workers (contract section 4, timing rules 2.5). One call is one AgentLoop turn:
 * context snapshot of the received messages, one turn plus a reservation of "estimated input + max_tokens" (in the
 * same transaction as the turn row and a fenced lease check), the upstream call with the server's fixed parameters,
 * then settle and a fenced commit.
 *
 * <p>Accounting invariants, on every exit path:
 * <ul>
 *   <li>no transaction is open while the model is called, so a takeover or cancel is never blocked by it;</li>
 *   <li>once the model answered, the call is settled whatever happened to the lease; the turn becomes
 *       RESPONSE_COMMITTED only if the lease is still held (one UPDATE with the epoch, owner and lease_until
 *       conditions), otherwise ABANDONED with the reply kept for audit, and the worker gets 409;</li>
 *   <li>a reservation that was not settled is released in {@code finally} (release only touches HELD rows), and a
 *       turn left REQUESTED by an unexpected error is marked FAILED, so nothing stays HELD or "in progress";</li>
 *   <li>the client disconnecting does not interrupt the request thread: the call completes, settles and commits,
 *       and a retry with the same Idempotency-Key gets the stored turn.</li>
 * </ul>
 * Retries with the same Idempotency-Key never call the model or charge again: a committed turn is replayed from
 * the database, a turn still REQUESTED answers 409 TURN_IN_PROGRESS (retryable), and the unique index on
 * (merchant_id, run_id, idempotency_key) settles a race between two identical requests (the loser's transaction,
 * reservation included, is rolled back).
 */
@Service
public class ExternalModelGateway {
    private static final Logger LOG = LoggerFactory.getLogger(ExternalModelGateway.class);
    static final String LOOP = "lg";
    /** Request fields the server sets itself; a worker may send them (SDK defaults) but they are overridden. */
    static final List<String> SERVER_FIXED = List.of(
            "model", "temperature", "max_tokens", "tools", "tool_choice", "response_format");
    private static final Set<String> ROLES = Set.of("system", "user", "assistant", "tool");
    private static final int MAX_KEY_LENGTH = 200;

    public record Result(int turnNo, Map<String, Object> body, List<String> overridden) {}

    private record Started(UUID turnId, int turnNo, UUID reservationId) {}

    private record TurnRow(UUID id, int turnNo, String status, String requestHash, String content, String finish,
                           String toolBatch, Integer inputTokens, Integer outputTokens, OffsetDateTime completedAt) {}

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;
    private final RunTokenService tokens;
    private final ExternalRunService runs;
    private final ChatModelGateway chat;
    private final ContextBuilder contexts;
    private final ToolBroker tools;
    private final BudgetService budget;
    private final CheckpointService checkpoints;
    private final RuntimeMetrics metrics;
    private final AgentSpecResolver specs;
    private final boolean structuredFinalOutput;

    public ExternalModelGateway(JdbcClient jdbc, ObjectMapper mapper, TransactionTemplate tx, RunTokenService tokens,
                                ExternalRunService runs, ChatModelGateway chat, ContextBuilder contexts,
                                ToolBroker tools, BudgetService budget, CheckpointService checkpoints,
                                RuntimeMetrics metrics, AgentSpecResolver specs,
                                @Value("${craftpilot.runtime.structured-final-output:false}")
                                boolean structuredFinalOutput) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.tx = tx;
        this.tokens = tokens;
        this.runs = runs;
        this.chat = chat;
        this.contexts = contexts;
        this.tools = tools;
        this.budget = budget;
        this.checkpoints = checkpoints;
        this.metrics = metrics;
        this.specs = specs;
        this.structuredFinalOutput = structuredFinalOutput;
    }

    public Result complete(String token, String idempotencyKey, JsonNode request) {
        // 1. token (401) and run state (409); a run past its deadline is failed here
        RunTokenClaims claims = tokens.verify(token);
        runs.requireActiveFailingDeadline(claims);

        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > MAX_KEY_LENGTH) {
            throw ApiFailure.badRequest("IDEMPOTENCY_KEY_REQUIRED",
                    "Idempotency-Key header is required (at most " + MAX_KEY_LENGTH + " characters)");
        }
        if (request == null || !request.isObject()) {
            throw ApiFailure.badRequest("INVALID_REQUEST", "Request body must be a chat completion request");
        }
        if (request.path("stream").asBoolean(false)) {
            throw ApiFailure.badRequest("STREAM_NOT_SUPPORTED", "stream=true is not supported");
        }
        JsonNode messageNodes = request.path("messages");
        if (!messageNodes.isArray() || messageNodes.isEmpty()) {
            throw ApiFailure.badRequest("INVALID_REQUEST", "messages must be a non-empty array");
        }
        for (JsonNode message : messageNodes) {
            if (!message.isObject() || !ROLES.contains(message.path("role").asText(""))) {
                throw ApiFailure.badRequest("INVALID_REQUEST", "Every message needs a role of " + ROLES);
            }
        }
        String instructions = specs.research().instructions();
        checkPrompt(messageNodes, instructions);
        List<String> overridden = SERVER_FIXED.stream().filter(request::has).toList();
        String requestHash = sha(mapper.writeValueAsString(messageNodes));

        // 2. idempotency
        TurnRow existing = findTurn(claims, idempotencyKey);
        if (existing != null) {
            return replay(existing, requestHash, overridden);
        }

        // 3-5. context snapshot, turn + reservation, lease check, all in one transaction
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = mapper.convertValue(messageNodes, List.class);
        List<Map<String, Object>> toolSchemas = tools.toolSchemas();
        Started started;
        try {
            started = tx.execute(status -> start(claims, idempotencyKey, requestHash, instructions, messages,
                    toolSchemas));
        } catch (DuplicateKeyException ex) {
            // a concurrent request won the key (or the turn number); its transaction holds the turn
            TurnRow winner = findTurn(claims, idempotencyKey);
            if (winner != null) {
                return replay(winner, requestHash, overridden);
            }
            throw ApiFailure.retryableConflict("TURN_IN_PROGRESS", "Another model call of this run is starting");
        } catch (ApiFailure ex) {
            if (AgentLoop.BUDGET_CODES.contains(ex.code()) || "DEADLINE".equals(ex.code())) {
                // same terminal reason as the Java loop; the refused reservation was rolled back with the turn
                tx.executeWithoutResult(status -> runs.failRun(claims.merchantId(), claims.surveyId(),
                        claims.runId(), claims.ticketId(), claims.leaseEpoch(), ex.code()));
            }
            throw ex;
        }

        // 5-7. upstream call outside any transaction, then settle and the fenced commit
        boolean settled = false;
        boolean turnFinished = false;
        try {
            long modelStart = System.nanoTime();
            InferResult infer;
            try {
                infer = chat.infer(claims.merchantId(), messages, toolSchemas, AgentLoop.MAX_OUTPUT_TOKENS,
                        structuredFinalOutput ? AgentLoop.FINAL_FORMAT : null);
            } catch (RuntimeException ex) {
                long failedNanos = System.nanoTime() - modelStart;
                metrics.modelCall(LOOP, false, failedNanos);
                jdbc.sql("""
                        UPDATE agent_turn SET status = 'FAILED', model_latency_ms = :modelMs,
                               completed_at = clock_timestamp()
                        WHERE merchant_id = :m AND id = :id AND status = 'REQUESTED'
                        """).param("m", claims.merchantId()).param("id", started.turnId())
                        .param("modelMs", RuntimeMetrics.millis(failedNanos)).update();
                turnFinished = true;
                String reason = "MODEL_" + ex.getClass().getSimpleName();
                Boolean failed = tx.execute(status -> runs.failRun(claims.merchantId(), claims.surveyId(),
                        claims.runId(), claims.ticketId(), claims.leaseEpoch(), reason));
                LOG.info("external_model_call_failed run={} turn={} reason={}", claims.runId(), started.turnNo(),
                        reason);
                if (!Boolean.TRUE.equals(failed)) {
                    runs.requireActive(claims); // lost meanwhile: report why (409)
                }
                throw ApiFailure.badGateway("MODEL_UPSTREAM_FAILED", "Model provider failed");
            }
            long modelNanos = System.nanoTime() - modelStart;
            metrics.modelCall(LOOP, true, modelNanos);

            tx.executeWithoutResult(status -> budget.settleModel(claims.merchantId(), started.reservationId(),
                    claims.runId(), infer.modelCallId(), infer.inputTokens(), infer.outputTokens(),
                    infer.estimatedCostUsd(), infer.usageAccuracy(), infer.providerRequestId()));
            settled = true;

            String toolBatch = toolBatch(infer.toolCalls());
            boolean committed = finish(claims, started.turnId(), infer, toolBatch, RuntimeMetrics.millis(modelNanos),
                    true);
            if (!committed) {
                finish(claims, started.turnId(), infer, toolBatch, RuntimeMetrics.millis(modelNanos), false);
                turnFinished = true;
                LOG.info("external_model_turn_abandoned run={} turn={} epoch={}", claims.runId(), started.turnNo(),
                        claims.leaseEpoch());
                runs.requireActive(claims);
                throw ApiFailure.conflict("LEASE_FENCE", "Lease is no longer held by this worker");
            }
            turnFinished = true;
            checkpoints.append(claims.merchantId(), claims.surveyId(), claims.runId(),
                    "turn-" + started.turnNo() + "-committed", "research", "RESPONSE_COMMITTED",
                    Map.of("turnId", started.turnId(), "toolCalls", infer.toolCalls().size()));
            return new Result(started.turnNo(), body(loadTurn(claims, started.turnId())), overridden);
        } finally {
            if (!settled) {
                // release only acts on HELD reservations, so this is safe on every exit path
                tx.executeWithoutResult(status -> budget.release(claims.merchantId(), started.reservationId(),
                        claims.runId()));
            }
            if (!turnFinished) {
                jdbc.sql("""
                        UPDATE agent_turn SET status = 'FAILED', completed_at = clock_timestamp()
                        WHERE merchant_id = :m AND id = :id AND status = 'REQUESTED'
                        """).param("m", claims.merchantId()).param("id", started.turnId()).update();
            }
        }
    }

    /** Exactly one system message, first, equal to the handed-out instructions (contract 4.1, decision 9.3). */
    private static void checkPrompt(JsonNode messages, String instructions) {
        int systems = 0;
        for (JsonNode message : messages) {
            if ("system".equals(message.path("role").asText())) {
                systems++;
            }
        }
        JsonNode first = messages.get(0);
        boolean ok = systems == 1
                && "system".equals(first.path("role").asText())
                && first.path("content").isString()
                && MessageDigest.isEqual(first.path("content").asText().getBytes(StandardCharsets.UTF_8),
                        instructions.getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            throw ApiFailure.unprocessable("PROMPT_MISMATCH",
                    "messages must start with the one system message handed out at claim, unchanged");
        }
    }

    private Started start(RunTokenClaims claims, String key, String requestHash, String instructions,
                          List<Map<String, Object>> messages, List<Map<String, Object>> toolSchemas) {
        UUID m = claims.merchantId();
        // the lease must still be ours right before the model call (2.5 rule 2); the row lock also orders turns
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
        int turnNo = jdbc.sql("""
                SELECT COALESCE(MAX(turn_no), 0) + 1 FROM agent_turn WHERE merchant_id = :m AND run_id = :run
                """).param("m", m).param("run", claims.runId()).query(Integer.class).single();

        long contextStart = System.nanoTime();
        int inputEstimate = TokenEstimator.estimate(mapper, messages, toolSchemas);
        AgentSpecResolver.ResolvedSpec spec = specs.research();
        UUID contextId = contexts.persist(m, claims.surveyId(), claims.runId(), claims.taskId(), messages,
                toolSchemas, inputEstimate, new ContextBuilder.SnapshotMeta(
                        ContextBuilder.instructionVersion(spec.id(), spec.version()), chat.modelName(),
                        AgentLoop.MAX_OUTPUT_TOKENS, "external", ContextBuilder.evidenceRefs(mapper, messages), "",
                        null));
        long contextNanos = System.nanoTime() - contextStart;
        metrics.contextBuild(LOOP, contextNanos);

        int reserveTokens = inputEstimate + AgentLoop.MAX_OUTPUT_TOKENS;
        BigDecimal reserveCost = chat.estimateCost(inputEstimate, AgentLoop.MAX_OUTPUT_TOKENS);
        UUID reservationId = budget.reserveTurn(m, claims.surveyId(), claims.runId(), reserveTokens, reserveCost);

        UUID turnId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO agent_turn
                (merchant_id, id, survey_id, run_id, task_id, turn_no, status, context_id, request_summary,
                 context_build_ms, idempotency_key, request_hash)
                VALUES (:m, :id, :survey, :run, :task, :n, 'REQUESTED', :ctx, :summary, :ctxMs, :key, :hash)
                """).param("m", m).param("id", turnId).param("survey", claims.surveyId())
                .param("run", claims.runId()).param("task", claims.taskId()).param("n", turnNo)
                .param("ctx", contextId).param("summary", "turn-" + turnNo)
                .param("ctxMs", RuntimeMetrics.millis(contextNanos)).param("key", key).param("hash", requestHash)
                .update();
        checkpoints.append(m, claims.surveyId(), claims.runId(), "turn-" + turnNo + "-requested", "research",
                "REQUESTED", Map.of("turnId", turnId, "turnNo", turnNo, "worker", claims.workerId()));
        return new Started(turnId, turnNo, reservationId);
    }

    /**
     * Writes the model's reply onto the REQUESTED turn. With {@code commit}, in one statement and only while this
     * token's worker still holds the lease (RESPONSE_COMMITTED); otherwise unconditionally as ABANDONED (also onto
     * a turn OrphanRecovery already abandoned when another worker recovered the run, so the reply is kept).
     */
    private boolean finish(RunTokenClaims claims, UUID turnId, InferResult infer, String toolBatch, int modelMs,
                           boolean commit) {
        String fence = commit ? """
                  AND EXISTS (
                    SELECT 1 FROM agent_run r
                    WHERE r.merchant_id = :m AND r.id = :run AND r.lease_epoch = :epoch AND r.lease_owner = :owner
                      AND r.lease_until > clock_timestamp() AND r.status IN ('RUNNING','RECOVERING'))
                """ : "";
        return jdbc.sql("""
                UPDATE agent_turn SET status = :status, model_call_id = :call, response_summary = :summary,
                       response_content = :content, finish_reason = :finish, tool_batch_json = CAST(:tools AS jsonb),
                       input_tokens = :tin, output_tokens = :tout, model_latency_ms = :modelMs,
                       completed_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :id
                  AND (status = 'REQUESTED' OR (:abandon AND status = 'ABANDONED' AND model_call_id IS NULL))
                """ + fence)
                .param("abandon", !commit)
                .param("status", commit ? "RESPONSE_COMMITTED" : "ABANDONED")
                .param("m", claims.merchantId()).param("id", turnId).param("run", claims.runId())
                .param("epoch", claims.leaseEpoch()).param("owner", claims.workerId())
                .param("call", infer.modelCallId()).param("summary", truncate(infer.content(), 900))
                .param("content", infer.content()).param("finish", truncate(infer.finishReason(), 30))
                .param("tools", toolBatch).param("tin", infer.inputTokens()).param("tout", infer.outputTokens())
                .param("modelMs", modelMs).update() == 1;
    }

    private Result replay(TurnRow turn, String requestHash, List<String> overridden) {
        if (!turn.requestHash().equals(requestHash)) {
            throw ApiFailure.unprocessable("IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used for a different request");
        }
        return switch (turn.status()) {
            case "RESPONSE_COMMITTED" -> new Result(turn.turnNo(), body(turn), overridden);
            case "REQUESTED" -> throw ApiFailure.retryableConflict("TURN_IN_PROGRESS",
                    "The model call for this Idempotency-Key is still running");
            case "ABANDONED" -> throw ApiFailure.conflict("LEASE_FENCE", "Lease is no longer held by this worker");
            default -> throw ApiFailure.conflict("RUN_NOT_ACTIVE", "The model call for this key failed");
        };
    }

    private TurnRow findTurn(RunTokenClaims claims, String key) {
        return jdbc.sql(TURN_SELECT + " AND idempotency_key = :key")
                .param("m", claims.merchantId()).param("run", claims.runId()).param("key", key)
                .query(this::turnRow).optional().orElse(null);
    }

    private TurnRow loadTurn(RunTokenClaims claims, UUID turnId) {
        return jdbc.sql(TURN_SELECT + " AND id = :id")
                .param("m", claims.merchantId()).param("run", claims.runId()).param("id", turnId)
                .query(this::turnRow).single();
    }

    private static final String TURN_SELECT = """
            SELECT id, turn_no, status, request_hash, response_content, finish_reason, tool_batch_json::text AS tools,
                   input_tokens, output_tokens, completed_at
            FROM agent_turn WHERE merchant_id = :m AND run_id = :run""";

    private TurnRow turnRow(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new TurnRow(rs.getObject("id", UUID.class), rs.getInt("turn_no"), rs.getString("status"),
                rs.getString("request_hash"), rs.getString("response_content"), rs.getString("finish_reason"),
                rs.getString("tools"), (Integer) rs.getObject("input_tokens"), (Integer) rs.getObject("output_tokens"),
                rs.getObject("completed_at", OffsetDateTime.class));
    }

    /** OpenAI chat.completion built from the stored turn, so the first answer and every replay are identical. */
    private Map<String, Object> body(TurnRow turn) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", turn.content());
        List<Map<String, Object>> calls = new ArrayList<>();
        if (turn.toolBatch() != null) {
            for (JsonNode call : mapper.readTree(turn.toolBatch())) {
                calls.add(Map.of("id", call.path("id").asText(), "type", "function", "function", Map.of(
                        "name", call.path("name").asText(), "arguments", call.path("arguments").asText())));
            }
        }
        if (!calls.isEmpty()) {
            message.put("tool_calls", calls);
        }
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", turn.finish() != null ? turn.finish() : calls.isEmpty() ? "stop" : "tool_calls");
        int in = turn.inputTokens() == null ? 0 : turn.inputTokens();
        int out = turn.outputTokens() == null ? 0 : turn.outputTokens();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", turn.id().toString());
        body.put("object", "chat.completion");
        body.put("created", turn.completedAt() == null ? 0 : turn.completedAt().toEpochSecond());
        body.put("model", chat.modelName());
        body.put("choices", List.of(choice));
        body.put("usage", Map.of("prompt_tokens", in, "completion_tokens", out, "total_tokens", in + out));
        return body;
    }

    private String toolBatch(List<ToolCall> calls) {
        List<Map<String, Object>> batch = new ArrayList<>();
        for (ToolCall call : calls) {
            batch.add(Map.of("id", call.providerCallId(), "name", call.toolName(),
                    "arguments", call.argumentsJson(), "ordinal", call.ordinal()));
        }
        return mapper.writeValueAsString(batch);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    static String sha(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
