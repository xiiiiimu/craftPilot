package com.craftpilot.runtime.context;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class ContextBuilder {
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public ContextBuilder(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Transactional
    public UUID persist(UUID merchant, UUID surveyId, UUID runId, UUID taskId, String instructions,
                        List<Map<String, Object>> messages, List<Map<String, Object>> toolSchemas,
                        List<UUID> evidenceRefs, int tokenEstimate, String omitted) {
        UUID id = UUID.randomUUID();
        try {
            jdbc.sql("""
                    INSERT INTO context_snapshot
                    (merchant_id, id, survey_id, run_id, task_id, instruction_version, messages_json,
                     tool_schemas_json, evidence_refs_json, token_estimate, omitted_reason)
                    VALUES (:m, :id, :survey, :run, :task, 'r3-ctx-1', CAST(:messages AS jsonb),
                            CAST(:tools AS jsonb), CAST(:evidence AS jsonb), :tokens, :omitted)
                    """).param("m", merchant).param("id", id).param("survey", surveyId).param("run", runId)
                    .param("task", taskId).param("messages", mapper.writeValueAsString(messages))
                    .param("tools", mapper.writeValueAsString(toolSchemas))
                    .param("evidence", mapper.writeValueAsString(evidenceRefs))
                    .param("tokens", tokenEstimate).param("omitted", omitted == null ? "" : omitted).update();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        return id;
    }

    public List<Map<String, Object>> buildMessages(UUID merchant, UUID surveyId, UUID runId, UUID ticketId,
                                                  String instructions, String objective) {
        return buildMessages(merchant, surveyId, runId, ticketId, null, instructions, objective);
    }

    public List<Map<String, Object>> buildMessages(UUID merchant, UUID surveyId, UUID runId, UUID ticketId,
                                                  UUID taskId, String instructions, String objective) {
        String task = authorizedSummary(merchant, surveyId, ticketId, objective);
        return legacyMessages(mapper, instructions, task, loadHistory(merchant, runId, taskId));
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
        int start = Math.max(0, history.size() - 6);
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
        return "Survey " + surveyId + " objective: " + objective
                + ". Authorized revisions: " + revisions
                + ". Active evidence count: " + evidence
                + ". Open feedback issues: " + issues
                + ". Use tools to inspect evidence before concluding. Cite only verified evidence IDs.";
    }
}
