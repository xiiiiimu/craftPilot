package com.craftpilot.runtime.workflow;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.runtime.business.BusinessPort;
import com.craftpilot.runtime.business.BusinessScope;
import com.craftpilot.runtime.checkpoint.CheckpointService;
import com.craftpilot.runtime.context.ContextBuilder;
import com.craftpilot.runtime.context.LayeredContext;
import com.craftpilot.runtime.context.ResearchMemorySelection;
import com.craftpilot.runtime.context.TokenEstimator;
import com.craftpilot.runtime.lease.LeaseHandle;
import com.craftpilot.runtime.ledger.BudgetService;
import com.craftpilot.runtime.metrics.RuntimeMetrics;
import com.craftpilot.runtime.release.AgentSpecResolver;
import com.craftpilot.runtime.model.ChatModelGateway;
import com.craftpilot.runtime.model.ChatModelGateway.InferResult;
import com.craftpilot.runtime.model.ChatModelGateway.ToolCall;
import com.craftpilot.runtime.tool.ToolBroker;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Service
public class AgentLoop {
    private static final Logger LOG = LoggerFactory.getLogger(AgentLoop.class);
    public static final int MAX_OUTPUT_TOKENS = 800;
    /**
     * P1-3: strict JSON Schema for the final answer instead of scraping the first '{' .. last '}'. Off by default
     * ({@code craftpilot.runtime.structured-final-output}): with gpt-4o-mini, sending it together with tools made the
     * model keep calling tools until a budget ran out (evaluation, dataset v2 dev split).
     */
    public static final Map<String, Object> FINAL_FORMAT = Map.of("type", "json_schema", "json_schema", Map.of(
            "name", "research_final", "strict", true, "schema", Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "recommendation", Map.of("type", "string",
                                    "enum", FinalAnswerValidator.RECOMMENDATIONS),
                            "summary", Map.of("type", "string"),
                            "evidenceIds", Map.of("type", "array", "items", Map.of("type", "string"))),
                    "required", List.of("recommendation", "summary", "evidenceIds"),
                    "additionalProperties", false)));
    /** Budget refusals that end the run with their own code as terminal_reason. */
    public static final Set<String> BUDGET_CODES = Set.of(
            "MAX_TURNS_EXCEEDED", "TOKEN_BUDGET_EXCEEDED", "COST_BUDGET_EXCEEDED");

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;
    private final ChatModelGateway chat;
    private final ContextBuilder contexts;
    private final ToolBroker tools;
    private final BudgetService budget;
    private final CheckpointService checkpoints;
    private final RuntimeMetrics metrics;
    private final AgentSpecResolver specs;
    private final FinalAnswerValidator validator;
    private final FinalAnswerRepair repair;
    private final BusinessPort business;
    private final com.craftpilot.runtime.followup.FollowupService followups;
    private final boolean structuredFinalOutput;
    private final boolean finalParseRepair;
    private final boolean researchMemory;
    private final int researchMemoryMaxItems;
    private final int researchMemoryMaxTokens;
    private final boolean publishResearchReport;
    private final boolean eventStream;
    /** S4: {@code legacy} (last 6 turns verbatim, the default) or {@code layered} (LayeredContext). */
    private String contextMode;
    /**
     * S4-6 ({@code craftpilot.runtime.turn-awareness}, off by default): every turn ends with a notice of the turns
     * left, and the last allowed turn is sent with {@code tool_choice: none} so the model has to answer (a
     * CONTROLLED_FINAL_TURN event marks it, so its answers can be counted separately).
     */
    private boolean turnAwareness;

    public AgentLoop(JdbcClient jdbc, ObjectMapper mapper, TransactionTemplate tx, ChatModelGateway chat,
                     ContextBuilder contexts, ToolBroker tools, BudgetService budget,
                     CheckpointService checkpoints, FinalAnswerValidator validator, RuntimeMetrics metrics,
                     AgentSpecResolver specs, FinalAnswerRepair repair, BusinessPort business,
                     com.craftpilot.runtime.followup.FollowupService followups,
                     @Value("${craftpilot.runtime.structured-final-output:false}") boolean structuredFinalOutput,
                     @Value("${craftpilot.runtime.context-mode:legacy}") String contextMode,
                     @Value("${craftpilot.runtime.turn-awareness:false}") boolean turnAwareness,
                     @Value("${craftpilot.runtime.final-parse-repair:true}") boolean finalParseRepair,
                     @Value("${craftpilot.runtime.research-memory:true}") boolean researchMemory,
                     @Value("${craftpilot.runtime.research-memory-max-items:5}") int researchMemoryMaxItems,
                     @Value("${craftpilot.runtime.research-memory-max-tokens:1500}") int researchMemoryMaxTokens,
                     @Value("${craftpilot.runtime.publish-research-report:true}") boolean publishResearchReport,
                     @Value("${craftpilot.runtime.run-event-stream:true}") boolean eventStream) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.tx = tx;
        this.chat = chat;
        this.contexts = contexts;
        this.tools = tools;
        this.budget = budget;
        this.checkpoints = checkpoints;
        this.validator = validator;
        this.metrics = metrics;
        this.specs = specs;
        this.repair = repair;
        this.business = business;
        this.followups = followups;
        this.structuredFinalOutput = structuredFinalOutput;
        this.contextMode = ContextBuilder.contextMode(contextMode);
        this.turnAwareness = turnAwareness;
        this.finalParseRepair = finalParseRepair;
        this.researchMemory = researchMemory;
        this.researchMemoryMaxItems = researchMemoryMaxItems;
        this.researchMemoryMaxTokens = researchMemoryMaxTokens;
        this.publishResearchReport = publishResearchReport;
        this.eventStream = eventStream;
    }

    /** The closing notice of a turn under turn awareness; {@code turn} counts from 1 up to {@code maxTurns}. */
    static String turnNotice(int turn, int maxTurns) {
        if (turn >= maxTurns) {
            return "Turn budget: this is turn " + turn + " of " + maxTurns + ", the last one. Tools are disabled for "
                    + "this turn: give your final answer now, in the required format, from what you have found so far.";
        }
        return "Turn budget: this is turn " + turn + " of " + maxTurns + "; " + (maxTurns - turn)
                + " more turn(s) after this one.";
    }

    public void executeResearch(UUID actor, UUID merchant, UUID surveyId, UUID runId, UUID taskId,
                                long leaseEpoch, LeaseHandle lease) {
        AgentSpecResolver.ResolvedSpec spec = specs.research();
        String instructions = spec.instructions();
        String instructionVersion = ContextBuilder.instructionVersion(spec.id(), spec.version());
        var ticket = jdbc.sql("""
                SELECT r.ticket_id, t.objective
                FROM agent_run r JOIN ticket t ON t.merchant_id = r.merchant_id AND t.id = r.ticket_id
                WHERE r.merchant_id = :m AND r.id = :run
                """).param("m", merchant).param("run", runId)
                .query((rs, i) -> Map.entry(rs.getObject("ticket_id", UUID.class), rs.getString("objective")))
                .single();
        UUID ticketId = ticket.getKey();
        String objective = ticket.getValue();
        List<UUID> memoryIds = List.of();
        int memoryTruncatedCount = 0;
        if (researchMemory) {
            List<BusinessPort.MemoryItem> active = business.listActiveMemory(merchant);
            List<ResearchMemorySelection.Item> candidates = active.stream()
                    .map(e -> new ResearchMemorySelection.Item(
                            e.id(), e.summary(), e.scopeType(), e.scopeKey(), e.publishedAt()))
                    .toList();
            ResearchMemorySelection.Result selected = ResearchMemorySelection.select(
                    candidates, surveyId, researchMemoryMaxItems, researchMemoryMaxTokens);
            memoryIds = selected.memoryIds();
            memoryTruncatedCount = selected.truncatedCount();
            objective = selected.appendToObjective(objective);
        }
        List<UUID> recordedMemoryIds = memoryIds;
        int recordedMemoryTruncated = memoryTruncatedCount;
        List<Map<String, Object>> toolSchemas = tools.researchToolSchemas(merchant, surveyId, runId);

        while (true) {
            if (!ownsLease(merchant, runId, leaseEpoch, lease, "turn-start")) {
                return;
            }
            if (deadlinePassed(merchant, runId)) {
                fail(merchant, surveyId, runId, ticketId, leaseEpoch, "DEADLINE");
                return;
            }
            if (isCancelRequested(merchant, runId)) {
                cancel(merchant, surveyId, runId, ticketId);
                return;
            }

            int turnNo = jdbc.sql("""
                    SELECT COALESCE(MAX(turn_no), 0) + 1 FROM agent_turn
                    WHERE merchant_id = :m AND run_id = :run
                    """).param("m", merchant).param("run", runId).query(Integer.class).single();

            // S4-6: the turn this call will use, counted like the MAX_TURNS check (turns_used + 1)
            String notice = null;
            boolean controlledFinal = false;
            if (turnAwareness) {
                var turns = jdbc.sql("SELECT max_turns, turns_used FROM agent_run WHERE merchant_id = :m AND id = :run")
                        .param("m", merchant).param("run", runId)
                        .query((rs, i) -> new int[] {rs.getInt("max_turns"), rs.getInt("turns_used")}).single();
                int current = turns[1] + 1;
                notice = turnNotice(current, turns[0]);
                controlledFinal = current >= turns[0];
            }

            long contextStart = System.nanoTime();
            ContextBuilder.BuiltContext context;
            try {
                context = LayeredContext.MODE.equals(contextMode)
                        ? contexts.buildLayered(merchant, surveyId, runId, ticketId, taskId, instructions, objective,
                                toolSchemas, MAX_OUTPUT_TOKENS, notice)
                        : contexts.build(merchant, surveyId, runId, ticketId, taskId, instructions, objective);
            } catch (LayeredContext.BudgetExceeded ex) {
                // S4-5: not even the never-cut part of the context fits what is left of the token budget
                LOG.info("runtime_context_budget_exceeded run={} required={} budget={}", runId, ex.required(),
                        ex.budget());
                if (isCancelRequested(merchant, runId)) {
                    cancel(merchant, surveyId, runId, ticketId);
                } else {
                    fail(merchant, surveyId, runId, ticketId, leaseEpoch, "CONTEXT_BUDGET_EXCEEDED");
                }
                return;
            }
            List<Map<String, Object>> messages = context.messages();
            String resumeNotice = followups.resumeNotice(merchant, runId);
            if (resumeNotice != null) {
                messages = new ArrayList<>(messages);
                messages.add(Map.of("role", "user", "content", resumeNotice));
            }
            if (notice != null && !LayeredContext.MODE.equals(contextMode)) {
                messages = new ArrayList<>(messages);
                messages.add(Map.of("role", "user", "content", notice));
            }
            int inputEstimate = TokenEstimator.estimate(mapper, messages, toolSchemas);
            ContextBuilder.SnapshotMeta meta = context.meta(instructionVersion, chat.modelName(), MAX_OUTPUT_TOKENS);
            if (researchMemory) {
                Map<String, Object> layers = meta.layers() == null ? new LinkedHashMap<>()
                        : new LinkedHashMap<>(meta.layers());
                layers.put("memoryIds", recordedMemoryIds);
                layers.put("memoryTruncatedCount", recordedMemoryTruncated);
                meta = new ContextBuilder.SnapshotMeta(meta.instructionVersion(), meta.modelName(),
                        meta.maxOutputTokens(), meta.contextMode(), meta.evidenceRefs(), meta.omitted(), layers);
            }
            UUID contextId = contexts.persist(merchant, surveyId, runId, taskId, messages, toolSchemas,
                    inputEstimate, meta);
            long contextNanos = System.nanoTime() - contextStart;
            metrics.contextBuild("research", contextNanos);

            // Reserve what this call can actually spend: the full prompt (re-sent every turn) plus max_tokens.
            int reserveTokens = inputEstimate + MAX_OUTPUT_TOKENS;
            BigDecimal reserveCost = chat.estimateCost(inputEstimate, MAX_OUTPUT_TOKENS);
            UUID reservationId;
            try {
                reservationId = tx.execute(status ->
                        budget.reserveTurn(merchant, surveyId, runId, reserveTokens, reserveCost));
            } catch (ApiFailure ex) {
                if (!BUDGET_CODES.contains(ex.code())) {
                    throw ex;
                }
                if (isCancelRequested(merchant, runId)) {
                    cancel(merchant, surveyId, runId, ticketId);
                } else {
                    fail(merchant, surveyId, runId, ticketId, leaseEpoch, ex.code());
                }
                return;
            }

            UUID turnId = UUID.randomUUID();
            InferResult infer;
            long modelNanos = 0;
            boolean settled = false;
            try {
                jdbc.sql("""
                        INSERT INTO agent_turn
                        (merchant_id, id, survey_id, run_id, task_id, turn_no, status, context_id, request_summary,
                         context_build_ms)
                        VALUES (:m, :id, :survey, :run, :task, :n, 'REQUESTED', :ctx, :summary, :ctxMs)
                        """).param("m", merchant).param("id", turnId).param("survey", surveyId).param("run", runId)
                        .param("task", taskId).param("n", turnNo).param("ctx", contextId)
                        .param("summary", "turn-" + turnNo).param("ctxMs", RuntimeMetrics.millis(contextNanos))
                        .update();
                checkpoints.append(merchant, surveyId, runId, "turn-" + turnNo + "-requested", "research",
                        "REQUESTED", Map.of("turnId", turnId, "turnNo", turnNo));
                if (eventStream) {
                    checkpoints.appendEvent(merchant, surveyId, runId, "TURN_STARTED",
                            Map.of("turnId", turnId, "turnNo", turnNo));
                }
                if (!ownsLease(merchant, runId, leaseEpoch, lease, "before-model-call")
                        || isCancelRequested(merchant, runId)) {
                    return; // the finally block releases the reservation
                }

                if (controlledFinal) {
                    checkpoints.appendEvent(merchant, surveyId, runId, "CONTROLLED_FINAL_TURN",
                            Map.of("turnId", turnId, "turnNo", turnNo));
                }
                long modelStart = System.nanoTime();
                try {
                    infer = chat.infer(merchant, messages, toolSchemas, MAX_OUTPUT_TOKENS,
                            structuredFinalOutput ? FINAL_FORMAT : null, controlledFinal ? "none" : "auto");
                    modelNanos = System.nanoTime() - modelStart;
                    metrics.modelCall("research", true, modelNanos);
                } catch (RuntimeException ex) {
                    long failedNanos = System.nanoTime() - modelStart;
                    metrics.modelCall("research", false, failedNanos);
                    jdbc.sql("""
                            UPDATE agent_turn SET status = 'FAILED', model_latency_ms = :modelMs,
                                   completed_at = clock_timestamp()
                            WHERE merchant_id = :m AND id = :id
                            """).param("m", merchant).param("id", turnId)
                            .param("modelMs", RuntimeMetrics.millis(failedNanos)).update();
                    fail(merchant, surveyId, runId, ticketId, leaseEpoch, "MODEL_" + ex.getClass().getSimpleName());
                    return;
                }

                tx.executeWithoutResult(status -> budget.settleModel(
                        merchant, reservationId, runId, infer.modelCallId(), infer.inputTokens(),
                        infer.outputTokens(), infer.estimatedCostUsd(), infer.usageAccuracy(),
                        infer.providerRequestId()));
                settled = true;
            } finally {
                if (!settled) {
                    // release only acts on HELD reservations, so this is safe on every exit path
                    tx.executeWithoutResult(status -> budget.release(merchant, reservationId, runId));
                }
            }

            if (!ownsLease(merchant, runId, leaseEpoch, lease, "after-model-call")
                    || isCancelRequested(merchant, runId)) {
                return;
            }

            List<Map<String, Object>> toolBatch = new ArrayList<>();
            for (ToolCall call : infer.toolCalls()) {
                toolBatch.add(Map.of(
                        "id", call.providerCallId(),
                        "name", call.toolName(),
                        "arguments", call.argumentsJson(),
                        "ordinal", call.ordinal()));
            }
            try {
                jdbc.sql("""
                        UPDATE agent_turn SET status = 'RESPONSE_COMMITTED', model_call_id = :call,
                               response_summary = :summary, response_content = :content,
                               tool_batch_json = CAST(:tools AS jsonb),
                               input_tokens = :tin, output_tokens = :tout, model_latency_ms = :modelMs,
                               completed_at = clock_timestamp()
                        WHERE merchant_id = :m AND id = :id
                        """).param("m", merchant).param("id", turnId).param("call", infer.modelCallId())
                        .param("summary", truncate(infer.content(), 900)).param("content", infer.content())
                        .param("tools", mapper.writeValueAsString(toolBatch))
                        .param("tin", infer.inputTokens()).param("tout", infer.outputTokens())
                        .param("modelMs", RuntimeMetrics.millis(modelNanos)).update();
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
            checkpoints.append(merchant, surveyId, runId, "turn-" + turnNo + "-committed", "research",
                    "RESPONSE_COMMITTED", Map.of("turnId", turnId, "toolCalls", toolBatch.size()));

            if (!infer.toolCalls().isEmpty()) {
                boolean followupCall = infer.toolCalls().stream()
                        .anyMatch(call -> "request_followup".equals(call.toolName()));
                if (tools.parallelReadonly() && infer.toolCalls().size() > 1 && !followupCall) {
                    if (!ownsLease(merchant, runId, leaseEpoch, lease, "before-tool")
                            || isCancelRequested(merchant, runId)) {
                        return;
                    }
                    List<ToolBroker.BatchCall> batch = new ArrayList<>();
                    for (ToolCall call : infer.toolCalls()) {
                        batch.add(new ToolBroker.BatchCall(call.ordinal(), call.toolName(), call.argumentsJson(),
                                call.providerCallId()));
                    }
                    List<Map<String, Object>> results = tools.dispatchParallel(actor, merchant, surveyId, runId,
                            taskId, turnId, leaseEpoch, batch);
                    for (int i = 0; i < batch.size(); i++) {
                        checkpoints.appendEvent(merchant, surveyId, runId, "TOOL_RESULT", Map.of(
                                "tool", batch.get(i).toolName(), "ordinal", batch.get(i).ordinal(),
                                "keys", results.get(i).keySet()));
                    }
                    if (paused(merchant, runId)) {
                        return;
                    }
                    continue;
                }
                for (ToolCall call : infer.toolCalls()) {
                    if (!ownsLease(merchant, runId, leaseEpoch, lease, "before-tool")
                            || isCancelRequested(merchant, runId)) {
                        return;
                    }
                    Map<String, Object> result = tools.dispatch(actor, merchant, surveyId, runId, taskId, turnId,
                            leaseEpoch, call.ordinal(), call.toolName(), call.argumentsJson(),
                            call.providerCallId());
                    checkpoints.appendEvent(merchant, surveyId, runId, "TOOL_RESULT", Map.of(
                            "tool", call.toolName(), "ordinal", call.ordinal(),
                            "keys", result.keySet()));
                    if (paused(merchant, runId)) {
                        return;
                    }
                }
                continue;
            }

            String answer = infer.content();
            if (finalParseRepair) {
                answer = repairAnswer(actor, merchant, surveyId, runId, taskId, ticketId, leaseEpoch, lease, answer);
                if (answer == null) {
                    return;
                }
            }

            // final answer path: the checks live in FinalAnswerValidator (shared with the external worker)
            switch (validator.validate("research", actor, merchant, surveyId, runId, ticketId, turnId,
                    answer)) {
                case FinalAnswerValidator.Outcome.Accepted accepted -> {
                    succeed(merchant, surveyId, runId, ticketId, taskId, accepted.finalOutput());
                    if (eventStream) {
                        checkpoints.appendEvent(merchant, surveyId, runId, "FINAL_ANSWER",
                                Map.of("recommendation", String.valueOf(accepted.finalOutput().get("recommendation"))));
                    }
                    publishIfEnabled(actor, merchant, surveyId, runId, ticketId, accepted.finalOutput());
                    return;
                }
                case FinalAnswerValidator.Outcome.Retry retry -> {
                    if (isTerminal(merchant, runId)) {
                        return;
                    }
                    continue; // one corrective turn
                }
                case FinalAnswerValidator.Outcome.Rejected rejected -> {
                    fail(merchant, surveyId, runId, ticketId, leaseEpoch, rejected.reason());
                    if ("INCONSISTENT_FINAL".equals(rejected.reason()) && !isTerminal(merchant, runId)) {
                        continue; // as before the extraction: only the consistency stage re-checks the run state
                    }
                    return;
                }
            }
        }
    }

    /**
     * Local repair first. If the answer is still not parseable, one model call with tools disabled and the strict
     * final schema converts the existing answer. The call is billed and counted as a turn. Returns {@code null}
     * when the run was already failed or stopped.
     */
    private String repairAnswer(UUID actor, UUID merchant, UUID surveyId, UUID runId, UUID taskId, UUID ticketId,
                                long leaseEpoch, LeaseHandle lease, String content) {
        FinalAnswerRepair.Result local = repair.repairLocally(content);
        if (local.parsed()) {
            return local.content();
        }
        if (!ownsLease(merchant, runId, leaseEpoch, lease, "before-parse-repair")
                || isCancelRequested(merchant, runId)) {
            return null;
        }
        if (!repair.hasConclusionWord(content)) {
            // No conclusion word to preserve: do not invent one. The validator then fails the parse.
            // A null model content is an unparseable answer, not a stopped run; null is reserved for that stop.
            return content == null ? "" : content;
        }
        int turnNo = jdbc.sql("""
                SELECT COALESCE(MAX(turn_no), 0) + 1 FROM agent_turn
                WHERE merchant_id = :m AND run_id = :run
                """).param("m", merchant).param("run", runId).query(Integer.class).single();
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content",
                "Convert the existing research answer into the required JSON object. Do not change the conclusion. "
                        + "Keep the same recommendation. Return only the JSON object."));
        messages.add(Map.of("role", "user", "content", content == null ? "" : content));
        int inputEstimate = TokenEstimator.estimate(mapper, messages, List.of());
        UUID reservationId;
        try {
            reservationId = tx.execute(status ->
                    budget.reserveTurn(merchant, surveyId, runId, inputEstimate + MAX_OUTPUT_TOKENS,
                            chat.estimateCost(inputEstimate, MAX_OUTPUT_TOKENS)));
        } catch (ApiFailure ex) {
            if (!BUDGET_CODES.contains(ex.code())) {
                throw ex;
            }
            fail(merchant, surveyId, runId, ticketId, leaseEpoch, ex.code());
            return null;
        }
        UUID turnId = UUID.randomUUID();
        boolean settled = false;
        try {
            jdbc.sql("""
                    INSERT INTO agent_turn
                    (merchant_id, id, survey_id, run_id, task_id, turn_no, status, request_summary)
                    VALUES (:m, :id, :survey, :run, :task, :n, 'REQUESTED', 'parse-repair')
                    """).param("m", merchant).param("id", turnId).param("survey", surveyId).param("run", runId)
                    .param("task", taskId).param("n", turnNo).update();
            InferResult repaired;
            long modelStart = System.nanoTime();
            try {
                repaired = chat.infer(merchant, messages, List.of(), MAX_OUTPUT_TOKENS, FINAL_FORMAT, "none");
                metrics.modelCall("research", true, System.nanoTime() - modelStart);
            } catch (RuntimeException ex) {
                metrics.modelCall("research", false, System.nanoTime() - modelStart);
                return content == null ? "" : content;
            }
            tx.executeWithoutResult(status -> budget.settleModel(
                    merchant, reservationId, runId, repaired.modelCallId(), repaired.inputTokens(),
                    repaired.outputTokens(), repaired.estimatedCostUsd(), repaired.usageAccuracy(),
                    repaired.providerRequestId()));
            settled = true;
            jdbc.sql("""
                    UPDATE agent_turn SET status = 'RESPONSE_COMMITTED', model_call_id = :call,
                           response_summary = :summary, response_content = :content,
                           tool_batch_json = CAST('[]' AS jsonb), completed_at = clock_timestamp()
                    WHERE merchant_id = :m AND id = :id
                    """).param("m", merchant).param("id", turnId).param("call", repaired.modelCallId())
                    .param("summary", truncate(repaired.content(), 900)).param("content", repaired.content())
                    .update();
            checkpoints.appendEvent(merchant, surveyId, runId, "FINAL_PARSE_REPAIR",
                    Map.of("stage", "model", "turnNo", turnNo));
            String converted = repaired.content();
            FinalAnswerRepair.Result after = repair.repairLocally(converted);
            String candidate = after.parsed() ? after.content() : converted;
            if (!repair.conclusionPreserved(content, candidate)) {
                return content == null ? "" : content;
            }
            return candidate;
        } finally {
            if (!settled) {
                tx.executeWithoutResult(status -> budget.release(merchant, reservationId, runId));
            }
        }
    }

    private void publishIfEnabled(UUID actor, UUID merchant, UUID surveyId, UUID runId, UUID ticketId,
                                  Map<String, Object> output) {
        if (!publishResearchReport) {
            return;
        }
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
                        // verified output should already be UUIDs
                    }
                }
            }
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("recommendation", output.get("recommendation"));
        report.put("summary", output.get("summary"));
        report.put("evidenceIds", evidenceIds);
        report.put("promptVersion", specs.research().version());
        BusinessScope scope = BusinessScope.forRun(jdbc, merchant, surveyId, ticketId, runId, actor);
        UUID reportId = business.publishResearchReport(scope, report, evidenceIds).reportId();
        UUID revisionId = jdbc.sql("""
                SELECT revision_id FROM ticket_revision
                WHERE merchant_id = :m AND ticket_id = :t ORDER BY revision_id LIMIT 1
                """).param("m", merchant).param("t", ticketId).query(UUID.class).single();
        business.requestMerchantDecision(scope, reportId, revisionId, String.valueOf(output.get("recommendation")));
    }

    private boolean paused(UUID merchant, UUID runId) {
        return jdbc.sql("SELECT status FROM agent_run WHERE merchant_id = :m AND id = :run")
                .param("m", merchant).param("run", runId).query(String.class).optional()
                .map(status -> "WAITING_APPROVAL".equals(status) || "WAITING_FOLLOWUP".equals(status))
                .orElse(false);
    }

    private boolean isTerminal(UUID merchant, UUID runId) {
        return jdbc.sql("SELECT status FROM agent_run WHERE merchant_id = :m AND id = :run")
                .param("m", merchant).param("run", runId).query(String.class).optional()
                .map(status -> List.of("FAILED", "SUCCEEDED", "CANCELLED").contains(status)).orElse(true);
    }

    private void succeed(UUID merchant, UUID surveyId, UUID runId, UUID ticketId, UUID taskId,
                         Map<String, Object> output) {
        try {
            jdbc.sql("""
                    UPDATE agent_run SET status = 'SUCCEEDED', final_output_json = CAST(:out AS jsonb),
                           current_node = 'publish', version = version + 1, updated_at = clock_timestamp()
                    WHERE merchant_id = :m AND id = :run AND status IN ('RUNNING','RECOVERING')
                    """).param("m", merchant).param("run", runId).param("out", mapper.writeValueAsString(output))
                    .update();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        jdbc.sql("""
                UPDATE agent_task SET status = 'SUCCEEDED', result_json = CAST(:out AS jsonb),
                       finished_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", taskId).param("out", write(output)).update();
        jdbc.sql("""
                UPDATE agent_run_attempt SET status = 'SUCCEEDED', updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = (SELECT attempt_id FROM agent_run WHERE merchant_id = :m AND id = :run)
                """).param("m", merchant).param("run", runId).update();
        jdbc.sql("""
                UPDATE assignment SET status = 'DONE', finished_at = clock_timestamp()
                WHERE merchant_id = :m AND id = (
                    SELECT assignment_id FROM agent_run_attempt a
                    JOIN agent_run r ON r.merchant_id = a.merchant_id AND r.attempt_id = a.id
                    WHERE r.merchant_id = :m AND r.id = :run)
                """).param("m", merchant).param("run", runId).update();
        jdbc.sql("""
                UPDATE ticket SET status = 'COMPLETED', version = version + 1, updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :t
                """).param("m", merchant).param("t", ticketId).update();
        checkpoints.append(merchant, surveyId, runId, "run-succeeded", "publish", "SUCCEEDED", output);
    }

    /**
     * Fails the run, but only while this loop still holds {@code leaseEpoch} (as the external gateway does): a worker
     * whose run was taken over, or cancelled (which also bumps the epoch), changes nothing, and the run is left to
     * its current owner or to the cancellation. The ticket and the RUN_FAILED event follow the run update.
     */
    private void fail(UUID merchant, UUID surveyId, UUID runId, UUID ticketId, long leaseEpoch, String reason) {
        int updated = jdbc.sql("""
                UPDATE agent_run SET status = 'FAILED', terminal_reason = :reason, version = version + 1,
                       updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :run AND lease_epoch = :epoch
                  AND status IN ('QUEUED','RUNNING','RECOVERING','CANCEL_REQUESTED')
                """).param("m", merchant).param("run", runId).param("epoch", leaseEpoch).param("reason", reason)
                .update();
        if (updated == 0) {
            LOG.info("runtime_fail_fenced run={} epoch={} reason={}", runId, leaseEpoch, reason);
            return;
        }
        jdbc.sql("""
                UPDATE ticket SET status = 'FAILED', terminal_reason = :reason, version = version + 1,
                       updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :t AND status NOT IN ('COMPLETED','CANCELLED','EXPIRED')
                """).param("m", merchant).param("t", ticketId).param("reason", reason).update();
        checkpoints.appendEvent(merchant, surveyId, runId, "RUN_FAILED", Map.of("reason", reason));
    }

    private void cancel(UUID merchant, UUID surveyId, UUID runId, UUID ticketId) {
        jdbc.sql("""
                UPDATE agent_run SET status = 'CANCELLED', version = version + 1, updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :run AND status = 'CANCEL_REQUESTED'
                """).param("m", merchant).param("run", runId).update();
        jdbc.sql("""
                UPDATE ticket SET status = 'CANCELLED', version = version + 1, updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :t AND status <> 'COMPLETED'
                """).param("m", merchant).param("t", ticketId).update();
        checkpoints.appendEvent(merchant, surveyId, runId, "RUN_CANCELLED", Map.of());
    }

    /**
     * Lease check at a loop checkpoint: the in-memory heartbeat state first (no database round trip), then the
     * fenced database check. A stale worker only logs and stops; it writes nothing for a run it no longer owns.
     */
    private boolean ownsLease(UUID merchant, UUID runId, long epoch, LeaseHandle lease, String checkpoint) {
        if (lease.isLost()) {
            LOG.info("runtime_lease_lost run={} epoch={} at={} source=heartbeat state={}", runId, epoch, checkpoint,
                    lease.state());
            return false;
        }
        if (!stillOwns(merchant, runId, epoch)) {
            LOG.info("runtime_lease_lost run={} epoch={} at={} source=database", runId, epoch, checkpoint);
            return false;
        }
        return true;
    }

    private boolean stillOwns(UUID merchant, UUID runId, long epoch) {
        return jdbc.sql("""
                SELECT 1 FROM agent_run
                WHERE merchant_id = :m AND id = :run AND lease_epoch = :epoch
                  AND lease_until > clock_timestamp()
                  AND status IN ('RUNNING','RECOVERING','CANCEL_REQUESTED')
                """).param("m", merchant).param("run", runId).param("epoch", epoch)
                .query(Integer.class).optional().isPresent();
    }

    private boolean isCancelRequested(UUID merchant, UUID runId) {
        return jdbc.sql("""
                SELECT 1 FROM agent_run WHERE merchant_id = :m AND id = :run AND status = 'CANCEL_REQUESTED'
                """).param("m", merchant).param("run", runId).query(Integer.class).optional().isPresent();
    }

    private boolean deadlinePassed(UUID merchant, UUID runId) {
        return jdbc.sql("""
                SELECT 1 FROM agent_run
                WHERE merchant_id = :m AND id = :run AND execution_deadline <= clock_timestamp()
                """).param("m", merchant).param("run", runId).query(Integer.class).optional().isPresent();
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private String write(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
