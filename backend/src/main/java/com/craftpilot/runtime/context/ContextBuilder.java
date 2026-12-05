package com.craftpilot.runtime.context;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class ContextBuilder {
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public ContextBuilder(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /**
     * What a snapshot records besides the messages (round4-todo 5): the real prompt version, the model and its
     * max_tokens, the context layout, the evidence IDs present in the messages, which turns were left out and why,
     * and (layered layout) the token estimate of each layer.
     */
    public record SnapshotMeta(String instructionVersion, String modelName, int maxOutputTokens, String contextMode,
                               List<UUID> evidenceRefs, String omitted, Map<String, Object> layers) {}

    /** The messages for one model call and what the snapshot should say about them. */
    public record BuiltContext(List<Map<String, Object>> messages, List<UUID> evidenceRefs, String omitted,
                               String mode, Map<String, Object> layers) {
        public SnapshotMeta meta(String instructionVersion, String modelName, int maxOutputTokens) {
            return new SnapshotMeta(instructionVersion, modelName, maxOutputTokens, mode, evidenceRefs, omitted,
                    layers);
        }
    }

    public static final String LEGACY = "legacy";
    static final int LEGACY_WINDOW = 6;

    @Transactional
    public UUID persist(UUID merchant, UUID surveyId, UUID runId, UUID taskId, List<Map<String, Object>> messages,
                        List<Map<String, Object>> toolSchemas, int tokenEstimate, SnapshotMeta meta) {
        UUID id = UUID.randomUUID();
        try {
            jdbc.sql("""
                    INSERT INTO context_snapshot
                    (merchant_id, id, survey_id, run_id, task_id, instruction_version, messages_json,
                     tool_schemas_json, evidence_refs_json, token_estimate, omitted_reason, model_name,
                     max_output_tokens, context_mode, layers_json)
                    VALUES (:m, :id, :survey, :run, :task, :version, CAST(:messages AS jsonb),
                            CAST(:tools AS jsonb), CAST(:evidence AS jsonb), :tokens, :omitted, :model,
                            :maxOut, :mode, CAST(:layers AS jsonb))
                    """).param("m", merchant).param("id", id).param("survey", surveyId).param("run", runId)
                    .param("task", taskId).param("version", clip(meta.instructionVersion(), 40))
                    .param("messages", mapper.writeValueAsString(messages))
                    .param("tools", mapper.writeValueAsString(toolSchemas))
                    .param("evidence", mapper.writeValueAsString(meta.evidenceRefs()))
                    .param("tokens", tokenEstimate)
                    .param("omitted", meta.omitted() == null ? "" : clip(meta.omitted(), 200))
                    .param("model", clip(meta.modelName(), 80)).param("maxOut", meta.maxOutputTokens())
                    .param("mode", meta.contextMode())
                    .param("layers", meta.layers() == null ? null : mapper.writeValueAsString(meta.layers()))
                    .update();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        return id;
    }

    /** Spec or skill id and version as recorded in context_snapshot.instruction_version. */
    public static String instructionVersion(String id, String version) {
        return id + "@" + version;
    }

    public List<Map<String, Object>> buildMessages(UUID merchant, UUID surveyId, UUID runId, UUID ticketId,
                                                  String instructions, String objective) {
        return buildMessages(merchant, surveyId, runId, ticketId, null, instructions, objective);
    }

    public List<Map<String, Object>> buildMessages(UUID merchant, UUID surveyId, UUID runId, UUID ticketId,
                                                  UUID taskId, String instructions, String objective) {
        return build(merchant, surveyId, runId, ticketId, taskId, instructions, objective).messages();
    }

    /** The pre-S4 layout (system prompt, task message, last 6 turns) with what the snapshot should record. */
    public BuiltContext build(UUID merchant, UUID surveyId, UUID runId, UUID ticketId, UUID taskId,
                              String instructions, String objective) {
        String task = authorizedSummary(merchant, surveyId, ticketId, objective);
        List<TurnRecord> history = loadHistory(merchant, runId, taskId);
        List<Map<String, Object>> messages = legacyMessages(mapper, instructions, task, history);
        int dropped = Math.max(0, history.size() - LEGACY_WINDOW);
        String omitted = dropped == 0 ? "" : "window: turns " + history.get(0).turnNo() + "-"
                + history.get(dropped - 1).turnNo() + " not sent (last " + LEGACY_WINDOW + " kept)";
        return new BuiltContext(messages, evidenceRefs(mapper, messages), omitted, LEGACY, null);
    }

    /** {@code craftpilot.runtime.context-mode}: {@code legacy} (default) or {@code layered}; anything else fails. */
    public static String contextMode(String raw) {
        String mode = raw == null ? LEGACY : raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (!mode.equals(LEGACY) && !mode.equals(LayeredContext.MODE)) {
            throw new IllegalStateException("craftpilot.runtime.context-mode must be 'legacy' or 'layered', got '"
                    + raw + "'");
        }
        return mode;
    }

    /**
     * The layered layout (S4-4) cut to the run's remaining token budget (S4-5): token_budget minus tokens_used, which
     * already holds every reservation, so a context that fits is one the reservation will accept.
     *
     * @throws LayeredContext.BudgetExceeded when even the never-cut part does not fit
     */
    public BuiltContext buildLayered(UUID merchant, UUID surveyId, UUID runId, UUID ticketId, UUID taskId,
                                     String instructions, String objective, List<Map<String, Object>> toolSchemas,
                                     int outputReserve, String notice) {
        int remaining = jdbc.sql("""
                SELECT token_budget - tokens_used FROM agent_run WHERE merchant_id = :m AND id = :run
                """).param("m", merchant).param("run", runId).query(Integer.class).single();
        return LayeredContext.assemble(mapper, instructions, taskCard(merchant, surveyId, ticketId, objective),
                loadHistory(merchant, runId, taskId), remaining, toolSchemas, outputReserve, notice);
    }

    /**
     * Evidence IDs present in the messages: every {@code evidenceId} field (and {@code validIds} entry) in a tool
     * message, in order of appearance.
     */
    public static List<UUID> evidenceRefs(ObjectMapper mapper, List<Map<String, Object>> messages) {
        Set<UUID> out = new LinkedHashSet<>();
        for (Map<String, Object> message : messages) {
            if (!"tool".equals(message.get("role")) || !(message.get("content") instanceof String content)) {
                continue;
            }
            try {
                collectEvidence(mapper.readTree(content), out);
            } catch (Exception ignored) {
                // not JSON: carries no structured evidence ID
            }
        }
        return List.copyOf(out);
    }

    static void collectEvidence(JsonNode node, Set<UUID> out) {
        if (node.isObject()) {
            for (var field : node.properties()) {
                if (field.getKey().equals("evidenceId")) {
                    addUuid(field.getValue(), out);
                } else if (field.getKey().equals("validIds")) {
                    field.getValue().forEach(v -> addUuid(v, out));
                } else {
                    collectEvidence(field.getValue(), out);
                }
            }
        } else if (node.isArray()) {
            node.forEach(child -> collectEvidence(child, out));
        }
    }

    private static void addUuid(JsonNode value, Set<UUID> out) {
        if (value != null && value.isString()) {
            try {
                out.add(UUID.fromString(value.asString()));
            } catch (IllegalArgumentException ignored) {
                // not an ID
            }
        }
    }

    static String clip(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    /** One committed turn of a run (or of one task of it) with the results of its tool calls. */
    public record TurnRecord(UUID id, int turnNo, String summary, String content, String toolsJson, String feedback,
                             List<ToolResultRecord> results) {}

    /** A finished tool call (SUCCEEDED or FAILED_FINAL) as stored in tool_invocation. */
    public record ToolResultRecord(int ordinal, String toolName, String status, String argumentsJson,
                                   String resultJson) {}

    /**
     * The committed turns of the run (of {@code taskId} when given) with their tool results, in turn order. Two
     * queries whatever the number of turns (round4-todo 7: no query per turn).
     */
    public List<TurnRecord> loadHistory(UUID merchant, UUID runId, UUID taskId) {
        String taskFilter = taskId == null ? "" : " AND task_id = :task";
        var turnQuery = jdbc.sql("""
                SELECT id, turn_no, response_summary, response_content, tool_batch_json::text AS tools,
                       consistency_feedback ->> 'message' AS feedback
                FROM agent_turn
                WHERE merchant_id = :m AND run_id = :run AND status = 'RESPONSE_COMMITTED'
                """ + taskFilter + " ORDER BY turn_no").param("m", merchant).param("run", runId);
        var resultQuery = jdbc.sql("""
                SELECT ti.turn_id, ti.ordinal, ti.tool_name, ti.status, ti.arguments_json::text AS args,
                       ti.result_json::text AS body
                FROM tool_invocation ti
                WHERE ti.merchant_id = :m AND ti.run_id = :run AND ti.status IN ('SUCCEEDED', 'FAILED_FINAL')
                """ + taskFilter.replace("task_id", "ti.task_id") + " ORDER BY ti.ordinal")
                .param("m", merchant).param("run", runId);
        if (taskId != null) {
            turnQuery = turnQuery.param("task", taskId);
            resultQuery = resultQuery.param("task", taskId);
        }
        Map<UUID, List<ToolResultRecord>> results = new HashMap<>();
        resultQuery.query((rs, i) -> {
            results.computeIfAbsent(rs.getObject("turn_id", UUID.class), id -> new ArrayList<>())
                    .add(new ToolResultRecord(rs.getInt("ordinal"), rs.getString("tool_name"), rs.getString("status"),
                            rs.getString("args"), rs.getString("body")));
            return null;
        }).list();
        return turnQuery.query((rs, i) -> {
            UUID id = rs.getObject("id", UUID.class);
            return new TurnRecord(id, rs.getInt("turn_no"), rs.getString("response_summary"),
                    rs.getString("response_content"), rs.getString("tools"), rs.getString("feedback"),
                    List.copyOf(results.getOrDefault(id, List.of())));
        }).list();
    }

    /** The pre-S4 layout: system prompt, task message, then the last 6 turns verbatim. */
    static List<Map<String, Object>> legacyMessages(ObjectMapper mapper, String instructions, String task,
                                                    List<TurnRecord> history) {
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", instructions));
        messages.add(Map.of("role", "user", "content", task));
        // a fixed window of the last 6 turns (not a token budget)
        int start = Math.max(0, history.size() - LEGACY_WINDOW);
        for (int i = start; i < history.size(); i++) {
            TurnRecord turn = history.get(i);
            messages.addAll(turnMessages(mapper, turn, turn.summary()));
            // Round 3: a final answer rejected by the consistency check (no tool calls) is shown again together with
            // the correction, so the next turn can fix it. S4-1: the whole answer (response_content), not the
            // 900-character response_summary, which would cut a long final answer into invalid JSON.
            if (turn.feedback() != null) {
                String full = turn.content() == null ? turn.summary() : turn.content();
                if (hasText(full)) {
                    messages.add(Map.of("role", "assistant", "content", full));
                }
                messages.add(Map.of("role", "user", "content", turn.feedback()));
            }
        }
        return messages;
    }

    /** A call the model made in a turn, from agent_turn.tool_batch_json. */
    record ToolCallRecord(String id, String name, String arguments, int ordinal) {}

    /** The calls of a turn, or {@code null} when tool_batch_json cannot be read. */
    static List<ToolCallRecord> calls(ObjectMapper mapper, TurnRecord turn) {
        String json = turn.toolsJson();
        if (json == null || !json.startsWith("[")) {
            return List.of();
        }
        try {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> batch = mapper.readValue(json, List.class);
            List<ToolCallRecord> out = new ArrayList<>();
            for (int i = 0; i < batch.size(); i++) {
                Map<String, Object> call = batch.get(i);
                Object ordinal = call.get("ordinal");
                out.add(new ToolCallRecord(String.valueOf(call.get("id")), String.valueOf(call.get("name")),
                        String.valueOf(call.get("arguments")),
                        ordinal instanceof Number n ? n.intValue() : i));
            }
            return out;
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * One turn as chat messages: the assistant message (text and the tool calls that have a result) and one tool
     * message per such call, matched on the call ordinal. round4-todo 8: a tool message is only sent for a call in
     * the assistant message right before it, and a call without a result (the run stopped before it ran) is left out,
     * since the provider rejects either kind of unpaired message. An unreadable batch keeps only the text.
     */
    static List<Map<String, Object>> turnMessages(ObjectMapper mapper, TurnRecord turn, String text) {
        List<Map<String, Object>> out = new ArrayList<>();
        List<ToolCallRecord> calls = calls(mapper, turn);
        Map<Integer, ToolResultRecord> results = new LinkedHashMap<>();
        for (ToolResultRecord result : turn.results()) {
            results.putIfAbsent(result.ordinal(), result);
        }
        List<ToolCallRecord> answered = calls == null ? List.of()
                : calls.stream().filter(c -> results.containsKey(c.ordinal())).toList();
        if (answered.isEmpty()) {
            // a final-answer turn adds nothing here (only a corrected one is replayed, by the caller)
            if (calls != null && calls.isEmpty()) {
                return out;
            }
            if (hasText(text)) {
                out.add(Map.of("role", "assistant", "content", text));
            }
            return out;
        }
        List<Map<String, Object>> toolCalls = new ArrayList<>();
        for (ToolCallRecord call : answered) {
            Map<String, Object> fn = new LinkedHashMap<>();
            fn.put("name", call.name());
            fn.put("arguments", call.arguments());
            Map<String, Object> tc = new LinkedHashMap<>();
            tc.put("id", call.id());
            tc.put("type", "function");
            tc.put("function", fn);
            toolCalls.add(tc);
        }
        Map<String, Object> assistant = new LinkedHashMap<>();
        assistant.put("role", "assistant");
        if (hasText(text)) {
            assistant.put("content", text);
        }
        assistant.put("tool_calls", toolCalls);
        out.add(assistant);
        for (ToolCallRecord call : answered) {
            String body = results.get(call.ordinal()).resultJson();
            out.add(Map.of("role", "tool", "tool_call_id", call.id(), "content", body == null ? "{}" : body));
        }
        return out;
    }

    static boolean hasText(String text) {
        return text != null && !text.isBlank() && !"null".equals(text);
    }

    /**
     * The task message the Java loop sends as the first user message every turn; handed to external workers at
     * claim so both paths give the model the same task description.
     */
    public String taskMessage(UUID merchant, UUID surveyId, UUID ticketId, String objective) {
        return authorizedSummary(merchant, surveyId, ticketId, objective);
    }

    private String authorizedSummary(UUID merchant, UUID surveyId, UUID ticketId, String objective) {
        LayeredContext.TaskCard card = taskCard(merchant, surveyId, ticketId, objective);
        return "Survey " + surveyId + " objective: " + objective
                + ". Authorized revisions: " + card.revisions()
                + ". Active evidence count: " + card.activeEvidence()
                + ". Open feedback issues: " + card.openIssues()
                + ". Use tools to inspect evidence before concluding. Cite only verified evidence IDs.";
    }

    LayeredContext.TaskCard taskCard(UUID merchant, UUID surveyId, UUID ticketId, String objective) {
        List<UUID> revisions = jdbc.sql("""
                SELECT revision_id FROM ticket_revision
                WHERE merchant_id = :m AND ticket_id = :t ORDER BY revision_id
                """).param("m", merchant).param("t", ticketId).query(UUID.class).list();
        long evidence = jdbc.sql("""
                SELECT COUNT(*) FROM evidence_ref
                WHERE merchant_id = :m AND survey_id = :survey AND visibility = 'ACTIVE'
                """).param("m", merchant).param("survey", surveyId).query(Long.class).single();
        long issues = jdbc.sql("""
                SELECT COUNT(*) FROM feedback_issue
                WHERE merchant_id = :m AND survey_id = :survey AND status = 'OPEN'
                """).param("m", merchant).param("survey", surveyId).query(Long.class).single();
        return new LayeredContext.TaskCard(surveyId, objective, revisions, evidence, issues);
    }
}
