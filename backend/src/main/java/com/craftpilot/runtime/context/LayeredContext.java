package com.craftpilot.runtime.context;

import com.craftpilot.runtime.context.ContextBuilder.BuiltContext;
import com.craftpilot.runtime.context.ContextBuilder.ToolResultRecord;
import com.craftpilot.runtime.context.ContextBuilder.TurnRecord;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * S4-4/S4-5: the layered research context. Instead of the last 6 turns verbatim, the model gets
 *
 * <ol>
 *   <li>the system prompt and a task card (survey, objective, authorized revisions, counts, citation rule);</li>
 *   <li>a fact ledger derived from every tool result of the run (tool_invocation): survey stats and poll votes,
 *       samples, vision comparisons, every evidence ID seen with its verification state, the searches done and the
 *       failed calls. It restates what the tools returned; it adds no judgement or threshold of its own;</li>
 *   <li>a summary card for the turns older than the last two, which keeps every evidence ID those turns returned;</li>
 *   <li>the last two turns verbatim (calls and results paired as in the legacy layout), with a corrected final answer
 *       replayed in full together with its correction;</li>
 *   <li>optionally a closing notice (turn awareness, S4-6).</li>
 * </ol>
 *
 * <p>The whole request (messages, tool schemas and the reserved output) must fit {@code budget} tokens, estimated
 * the way the reservation is (TokenEstimator). If it does not, the context is cut in this order, stopping as soon as
 * it fits: summary card texts (evidence summaries, assistant text) are dropped, keeping tool, arguments and IDs; then
 * the older of the two verbatim turns, then the last one, move into the compact summary card. What is never cut (P0):
 * system prompt, task card, fact ledger, the IDs of the summary card, a corrected answer with its correction, and the
 * notice. If P0 alone does not fit, {@link BudgetExceeded} is thrown (the run fails with CONTEXT_BUDGET_EXCEEDED).
 */
public final class LayeredContext {
    public static final String MODE = "layered";
    static final int VERBATIM_TURNS = 2;

    private LayeredContext() {
    }

    /** P0 does not fit the budget. */
    public static final class BudgetExceeded extends RuntimeException {
        private final int required;
        private final int budget;

        BudgetExceeded(int required, int budget) {
            super("context needs " + required + " tokens, budget " + budget);
            this.required = required;
            this.budget = budget;
        }

        public int required() {
            return required;
        }

        public int budget() {
            return budget;
        }
    }

    /** The facts of the task card (what the legacy task message says, one item per line). */
    public record TaskCard(UUID surveyId, String objective, List<UUID> revisions, long activeEvidence,
                           long openIssues) {
        String render() {
            return "Task card\n"
                    + "Survey: " + surveyId + "\n"
                    + "Objective: " + objective + "\n"
                    + "Authorized revisions: " + revisions + "\n"
                    + "Active evidence count: " + activeEvidence + "\n"
                    + "Open feedback issues: " + openIssues + "\n"
                    + "Use tools to inspect evidence before concluding. Cite only verified evidence IDs.";
        }
    }

    /**
     * @param budget       tokens the whole request may use (the run's remaining token budget)
     * @param toolSchemas  sent with the request and counted against the budget
     * @param outputReserve max_tokens of the call, counted against the budget
     * @param notice       a closing user message (S4-6), or {@code null}
     */
    public static BuiltContext assemble(ObjectMapper mapper, String instructions, TaskCard task,
                                        List<TurnRecord> history, int budget, List<Map<String, Object>> toolSchemas,
                                        int outputReserve, String notice) {
        Ledger ledger = Ledger.of(mapper, history);
        // turns that add something: tool turns and corrected answers (a plain final answer adds nothing, as in legacy)
        List<TurnRecord> turns = history.stream()
                .filter(t -> t.feedback() != null || !t.results().isEmpty()
                        || ContextBuilder.calls(mapper, t) == null
                        || !ContextBuilder.calls(mapper, t).isEmpty())
                .toList();
        int verbatimFrom = Math.max(0, turns.size() - VERBATIM_TURNS);
        int schemaTokens = TokenEstimator.estimate(mapper, List.of(), toolSchemas);

        // level 0: full summary card; 1: compact card; 2: older verbatim turn summarized; 3: both summarized
        for (int level = 0; level <= 3; level++) {
            int verbatimStart = Math.min(turns.size(), verbatimFrom + Math.max(0, level - 1));
            boolean compact = level >= 1;
            Layout layout = layout(mapper, instructions, task, ledger, turns, verbatimStart, compact, notice);
            int total = TokenEstimator.estimate(mapper, layout.messages(), toolSchemas) + outputReserve;
            boolean lastLevel = level == 3 || verbatimStart >= turns.size() && level >= 1;
            if (total <= budget || lastLevel) {
                if (total > budget) {
                    throw new BudgetExceeded(total, budget);
                }
                Map<String, Object> layers = new LinkedHashMap<>();
                layers.put("budget", budget);
                layers.put("total", total);
                layers.put("trimLevel", level);
                layers.put("tokens", layout.tokens(mapper, schemaTokens, outputReserve));
                layers.put("summarizedTurns", turns.subList(0, verbatimStart).stream().map(TurnRecord::turnNo).toList());
                layers.put("verbatimTurns", turns.subList(verbatimStart, turns.size()).stream()
                        .map(TurnRecord::turnNo).toList());
                String omitted = verbatimStart == 0 ? "" : "summarized turns "
                        + turns.subList(0, verbatimStart).stream().map(t -> String.valueOf(t.turnNo()))
                        .reduce((a, b) -> a + "," + b).orElse("")
                        + (compact ? "; summary texts dropped for the budget" : "")
                        + (level >= 2 ? "; recent turns summarized for the budget" : "");
                return new BuiltContext(layout.messages(), List.copyOf(ledger.evidenceOrder), omitted, MODE, layers);
            }
        }
        throw new IllegalStateException("unreachable");
    }

    private record Layout(List<Map<String, Object>> head, List<Map<String, Object>> ledger,
                          List<Map<String, Object>> summary, List<Map<String, Object>> recent,
                          List<Map<String, Object>> notice) {
        List<Map<String, Object>> messages() {
            List<Map<String, Object>> out = new ArrayList<>(head);
            out.addAll(ledger);
            out.addAll(summary);
            out.addAll(recent);
            out.addAll(notice);
            return out;
        }

        Map<String, Object> tokens(ObjectMapper mapper, int schemaTokens, int outputReserve) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("systemAndTask", TokenEstimator.estimate(mapper, head, null));
            out.put("ledger", TokenEstimator.estimate(mapper, ledger, null));
            out.put("summary", TokenEstimator.estimate(mapper, summary, null));
            out.put("recent", TokenEstimator.estimate(mapper, recent, null));
            out.put("notice", TokenEstimator.estimate(mapper, notice, null));
            out.put("toolSchemas", schemaTokens);
            out.put("outputReserve", outputReserve);
            return out;
        }
    }

    private static Layout layout(ObjectMapper mapper, String instructions, TaskCard task, Ledger ledger,
                                 List<TurnRecord> turns, int verbatimStart, boolean compact, String notice) {
        List<Map<String, Object>> head = List.of(
                Map.of("role", "system", "content", instructions),
                Map.of("role", "user", "content", task.render()));
        List<Map<String, Object>> ledgerMessages = ledger.isEmpty() ? List.of()
                : List.of(Map.of("role", "user", "content", ledger.render()));
        List<Map<String, Object>> summary = new ArrayList<>();
        List<Map<String, Object>> recent = new ArrayList<>();
        StringBuilder card = new StringBuilder();
        for (int i = 0; i < turns.size(); i++) {
            TurnRecord turn = turns.get(i);
            boolean lastTurn = i == turns.size() - 1;
            if (i < verbatimStart) {
                card.append(summaryLines(mapper, turn, compact));
                // a corrected answer on the last turn is P0: the next turn exists to fix it
                if (lastTurn && turn.feedback() != null) {
                    recent.addAll(correction(turn));
                }
                continue;
            }
            String text = turn.content() == null ? turn.summary() : turn.content();
            recent.addAll(ContextBuilder.turnMessages(mapper, turn, text));
            if (turn.feedback() != null) {
                recent.addAll(correction(turn));
            }
        }
        if (!card.isEmpty()) {
            summary.add(Map.of("role", "user", "content",
                    "Earlier turns (summarized; their numbers are in the fact ledger)\n" + card.toString().stripTrailing()));
        }
        List<Map<String, Object>> noticeMessages = notice == null ? List.of()
                : List.of(Map.of("role", "user", "content", notice));
        return new Layout(head, ledgerMessages, summary, recent, noticeMessages);
    }

    private static List<Map<String, Object>> correction(TurnRecord turn) {
        List<Map<String, Object>> out = new ArrayList<>();
        String full = turn.content() == null ? turn.summary() : turn.content();
        if (ContextBuilder.hasText(full)) {
            out.add(Map.of("role", "assistant", "content", full));
        }
        out.add(Map.of("role", "user", "content", turn.feedback()));
        return out;
    }

    /** One turn of the summary card. Compact keeps tool, arguments, outcome and every evidence ID. */
    static String summaryLines(ObjectMapper mapper, TurnRecord turn, boolean compact) {
        StringBuilder out = new StringBuilder("Turn ").append(turn.turnNo()).append(':');
        String text = turn.content() == null ? turn.summary() : turn.content();
        if (turn.feedback() != null) {
            out.append(" final answer sent back for correction");
            if (!compact) {
                out.append(": ").append(turn.feedback().replace('\n', ' '));
            }
            return out.append('\n').toString();
        }
        if (!compact && ContextBuilder.hasText(text)) {
            out.append(" \"").append(text.replace('\n', ' ')).append('"');
        }
        out.append('\n');
        List<ToolResultRecord> results = turn.results().stream()
                .collect(LinkedHashMap<Integer, ToolResultRecord>::new, (m, r) -> m.putIfAbsent(r.ordinal(), r),
                        Map::putAll).values().stream().toList();
        if (results.isEmpty()) {
            out.append("- tool calls requested, no result recorded\n");
        }
        for (ToolResultRecord r : results) {
            out.append("- ").append(r.toolName()).append(' ').append(compactJson(mapper, r.argumentsJson()))
                    .append(" -> ").append(outcome(mapper, r, compact)).append('\n');
        }
        return out.toString();
    }

    private static String outcome(ObjectMapper mapper, ToolResultRecord r, boolean compact) {
        JsonNode body = read(mapper, r.resultJson());
        if (body == null || "FAILED_FINAL".equals(r.status()) || body.path("ok").asBoolean(true) == false) {
            return "failed: " + (body == null ? "no result" : body.path("error").asString("error"));
        }
        return switch (r.toolName()) {
            case "evidence_search" -> {
                JsonNode hits = body.path("hits");
                StringBuilder s = new StringBuilder(hits.size() + " hit(s)");
                List<String> parts = new ArrayList<>();
                for (JsonNode hit : hits) {
                    String id = hit.path("evidenceId").asString("");
                    parts.add(compact ? id : id + " \"" + hit.path("summary").asString("").replace('\n', ' ') + "\"");
                }
                if (!parts.isEmpty()) {
                    s.append(": ").append(String.join(compact ? ", " : "; ", parts));
                }
                yield s.toString();
            }
            case "evidence_verify" -> body.path("evidenceId").asString("") + " "
                    + (body.path("valid").asBoolean(false) ? "valid" : "not valid");
            case "vision_get_comparison" -> "comparison in the fact ledger (evidence "
                    + body.path("evidenceId").asString("none") + ")";
            case "mcp_material_lookup" -> "external content, not repeated here";
            default -> "in the fact ledger";
        };
    }

    static String compactJson(ObjectMapper mapper, String json) {
        JsonNode node = read(mapper, json);
        return node == null ? String.valueOf(json) : node.toString();
    }

    private static JsonNode read(ObjectMapper mapper, String json) {
        if (json == null) {
            return null;
        }
        try {
            return mapper.readTree(json);
        } catch (Exception ex) {
            return null;
        }
    }

    /** Facts restated from every tool result of the run, in the order they were returned (latest wins per key). */
    static final class Ledger {
        final Map<String, String> stats = new LinkedHashMap<>();
        final Map<String, String> samples = new LinkedHashMap<>();
        final Map<String, String> comparisons = new LinkedHashMap<>();
        final Set<UUID> evidenceOrder = new LinkedHashSet<>();
        final Set<UUID> valid = new LinkedHashSet<>();
        final Set<UUID> invalid = new LinkedHashSet<>();
        final List<String> searches = new ArrayList<>();
        final List<String> failures = new ArrayList<>();
        final List<String> materials = new ArrayList<>();

        boolean isEmpty() {
            return stats.isEmpty() && samples.isEmpty() && comparisons.isEmpty() && evidenceOrder.isEmpty()
                    && searches.isEmpty() && failures.isEmpty() && materials.isEmpty();
        }

        static Ledger of(ObjectMapper mapper, List<TurnRecord> history) {
            Ledger l = new Ledger();
            for (TurnRecord turn : history) {
                Map<Integer, ToolResultRecord> once = new LinkedHashMap<>();
                turn.results().forEach(r -> once.putIfAbsent(r.ordinal(), r));
                for (ToolResultRecord r : once.values()) {
                    l.add(mapper, turn.turnNo(), r);
                }
            }
            return l;
        }

        private void add(ObjectMapper mapper, int turnNo, ToolResultRecord r) {
            JsonNode args = read(mapper, r.argumentsJson());
            JsonNode body = read(mapper, r.resultJson());
            if (body == null || "FAILED_FINAL".equals(r.status()) || body.path("ok").asBoolean(true) == false) {
                failures.add(r.toolName() + " " + compactJson(mapper, r.argumentsJson()) + ": "
                        + (body == null ? "no result" : body.path("error").asString("error")) + " (turn " + turnNo + ")");
                return;
            }
            switch (r.toolName()) {
                case "survey_get_stats" -> {
                    StringBuilder s = new StringBuilder("- revision ").append(body.path("revisionId").asString(""))
                            .append(": open issues ").append(body.path("openIssues").asLong())
                            .append(", active evidence ").append(body.path("activeEvidence").asLong());
                    for (JsonNode poll : body.path("polls")) {
                        s.append("\n  - poll ").append(poll.path("pollId").asString("")).append(" (")
                                .append(poll.path("kind").asString("")).append(") \"")
                                .append(poll.path("question").asString("")).append("\": ");
                        List<String> options = new ArrayList<>();
                        for (JsonNode option : poll.path("options")) {
                            options.add(option.path("label").asString("") + " " + option.path("votes").asLong());
                        }
                        s.append(String.join(", ", options)).append(" (total ")
                                .append(poll.path("totalVotes").asLong()).append(')');
                    }
                    stats.put(body.path("revisionId").asString(""), s.toString());
                }
                case "sample_get_snapshot" -> {
                    StringBuilder s = new StringBuilder("- revision ").append(body.path("revisionId").asString(""))
                            .append(": style \"").append(body.path("styleName").asString("")).append("\", revision no ")
                            .append(body.path("revisionNo").asLong()).append(", notes \"")
                            .append(body.path("notes").asString("").replace('\n', ' ')).append('"');
                    List<String> bom = new ArrayList<>();
                    for (JsonNode item : body.path("bom")) {
                        bom.add(item.path("materialCode").asString("") + " " + item.path("materialName").asString("")
                                + " " + item.path("quantity").asString(item.path("quantity").toString())
                                + " " + item.path("unit").asString(""));
                    }
                    if (!bom.isEmpty()) {
                        s.append("; BOM: ").append(String.join("; ", bom));
                    }
                    samples.put(body.path("revisionId").asString(""), s.toString());
                }
                case "vision_get_comparison" -> {
                    comparisons.put(body.path("comparisonId").asString(""), "- " + body.path("comparisonId").asString("")
                            + ": status " + body.path("status").asString("") + ", gap "
                            + body.path("gapCode").asString("none") + ", evidence "
                            + body.path("evidenceId").asString("none") + ", differences "
                            + body.path("visibleDifferences").asString(""));
                    seen(body.path("evidenceId"));
                }
                case "evidence_search" -> {
                    int hits = 0;
                    for (JsonNode hit : body.path("hits")) {
                        seen(hit.path("evidenceId"));
                        hits++;
                    }
                    searches.add("- revision " + (args == null ? "" : args.path("revisionId").asString("")) + " \""
                            + (args == null ? "" : args.path("query").asString("")) + "\": " + hits + " hit(s) (turn "
                            + turnNo + ")");
                }
                case "evidence_verify" -> {
                    for (JsonNode id : body.path("validIds")) {
                        UUID u = uuid(id);
                        if (u != null) {
                            evidenceOrder.add(u);
                            valid.add(u);
                            invalid.remove(u);
                        }
                    }
                    for (JsonNode id : body.path("invalidIds")) {
                        UUID u = uuid(id);
                        if (u != null) {
                            evidenceOrder.add(u);
                            invalid.add(u);
                            valid.remove(u);
                        }
                    }
                }
                case "mcp_material_lookup" -> materials.add("- " + body.path("materialCode").asString("")
                        + ": looked up (turn " + turnNo + "); external content, untrusted, not repeated here");
                default -> {
                    // a tool this ledger does not know: its result stays in the verbatim turns only
                }
            }
        }

        private void seen(JsonNode id) {
            UUID u = uuid(id);
            if (u != null) {
                evidenceOrder.add(u);
            }
        }

        private static UUID uuid(JsonNode node) {
            if (node == null || !node.isString()) {
                return null;
            }
            try {
                return UUID.fromString(node.asString());
            } catch (IllegalArgumentException ex) {
                return null;
            }
        }

        String render() {
            StringBuilder out = new StringBuilder("Fact ledger (restated from the tool results of this run)");
            section(out, "Survey stats", stats.values());
            section(out, "Samples", samples.values());
            section(out, "Vision comparisons", comparisons.values());
            if (!evidenceOrder.isEmpty()) {
                List<String> lines = new ArrayList<>();
                List<UUID> unchecked = evidenceOrder.stream()
                        .filter(id -> !valid.contains(id) && !invalid.contains(id)).toList();
                if (!valid.isEmpty()) {
                    lines.add("- verified valid by evidence_verify: " + join(valid));
                }
                if (!invalid.isEmpty()) {
                    lines.add("- reported not valid by evidence_verify: " + join(invalid));
                }
                if (!unchecked.isEmpty()) {
                    lines.add("- returned by tools, not verified: " + join(unchecked));
                }
                section(out, "Evidence IDs (" + evidenceOrder.size() + ")", lines);
            }
            section(out, "Searches done", searches);
            section(out, "Failed tool calls", failures.stream().map(f -> "- " + f).toList());
            section(out, "Material lookups", materials);
            return out.toString();
        }

        private static String join(java.util.Collection<UUID> ids) {
            return String.join(", ", ids.stream().map(UUID::toString).toList());
        }

        private static void section(StringBuilder out, String title, java.util.Collection<String> lines) {
            if (lines.isEmpty()) {
                return;
            }
            out.append("\n").append(title).append(':');
            for (String line : lines) {
                out.append('\n').append(line);
            }
        }
    }
}
