package com.craftpilot.runtime.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.craftpilot.runtime.context.ContextBuilder.BuiltContext;
import com.craftpilot.runtime.context.ContextBuilder.ToolResultRecord;
import com.craftpilot.runtime.context.ContextBuilder.TurnRecord;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/** S4-4/S4-5: the layered layout and its token-budget cuts, without a database. */
class LayeredContextTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID SURVEY = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID REV = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
    private static final UUID POLL = UUID.fromString("00000000-0000-0000-0000-0000000000b1");
    private static final UUID E1 = UUID.fromString("00000000-0000-0000-0000-0000000000e1");
    private static final UUID E2 = UUID.fromString("00000000-0000-0000-0000-0000000000e2");
    private static final UUID E3 = UUID.fromString("00000000-0000-0000-0000-0000000000e3");
    private static final LayeredContext.TaskCard CARD =
            new LayeredContext.TaskCard(SURVEY, "Decide whether to produce", List.of(REV), 5, 1);
    private static final List<Map<String, Object>> SCHEMAS = List.of(Map.of("type", "function",
            "function", Map.of("name", "t", "parameters", Map.of("type", "object"))));
    private static final int UNLIMITED = 1_000_000;

    static TurnRecord toolTurn(int no, String tool, String args, String result) {
        String id = "call_" + no;
        String batch = JSON.writeValueAsString(List.of(Map.of("id", id, "name", tool, "arguments", args, "ordinal", 0)));
        return new TurnRecord(UUID.randomUUID(), no, null, null, batch, null,
                List.of(new ToolResultRecord(0, tool, "SUCCEEDED", args, result)));
    }

    static String stats(int willBuy, int willNot) {
        return "{\"polls\": [{\"kind\": \"PURCHASE_INTENT\", \"pollId\": \"" + POLL + "\", \"options\": [{\"label\": "
                + "\"会买\", \"votes\": " + willBuy + "}, {\"label\": \"不会买\", \"votes\": " + willNot + "}], "
                + "\"question\": \"开售后会买吗？\", \"totalVotes\": " + (willBuy + willNot) + "}], \"openIssues\": 1, "
                + "\"revisionId\": \"" + REV + "\", \"activeEvidence\": 5}";
    }

    static String search(UUID... ids) {
        List<String> hits = new ArrayList<>();
        for (UUID id : ids) {
            hits.add("{\"score\": 0.9, \"chunkId\": \"" + UUID.randomUUID() + "\", \"summary\": \"opinion about "
                    + id.toString().substring(32) + " " + "细节".repeat(40) + "\", \"evidenceId\": \"" + id + "\"}");
        }
        return "{\"hits\": [" + String.join(", ", hits) + "], \"retrievalMode\": \"HYBRID\"}";
    }

    static String verify(UUID id, boolean valid) {
        return "{\"valid\": " + valid + ", \"validIds\": [" + (valid ? "\"" + id + "\"" : "") + "], \"evidenceId\": \""
                + id + "\", \"invalidIds\": [" + (valid ? "" : "\"" + id + "\"") + "]}";
    }

    static List<TurnRecord> fourTurns() {
        String searchArgs = "{\"revisionId\":\"" + REV + "\",\"query\":\"掉毛\"}";
        return List.of(
                toolTurn(1, "survey_get_stats", "{\"revisionId\":\"" + REV + "\"}", stats(2, 1)),
                toolTurn(2, "evidence_search", searchArgs, search(E1, E2)),
                toolTurn(3, "evidence_verify", "{\"evidenceId\":\"" + E1 + "\"}", verify(E1, true)),
                toolTurn(4, "evidence_search", "{\"revisionId\":\"" + REV + "\",\"query\":\"颜色\"}", search(E3)));
    }

    static BuiltContext assemble(List<TurnRecord> history, int budget, String notice) {
        return LayeredContext.assemble(JSON, "SYS", CARD, history, budget, SCHEMAS, 800, notice);
    }

    static String text(BuiltContext context) {
        return JSON.writeValueAsString(context.messages());
    }

    @Test
    void theFirstTurnIsTheSystemPromptAndTheTaskCard() {
        BuiltContext context = assemble(List.of(), UNLIMITED, null);

        assertThat(context.messages()).hasSize(2);
        assertThat(context.messages().get(0)).isEqualTo(Map.of("role", "system", "content", "SYS"));
        assertThat((String) context.messages().get(1).get("content")).contains(
                "Survey: " + SURVEY, "Objective: Decide whether to produce", "Authorized revisions: [" + REV + "]",
                "Active evidence count: 5", "Open feedback issues: 1", "Cite only verified evidence IDs.");
        assertThat(context.mode()).isEqualTo("layered");
    }

    @Test
    void theLedgerRestatesStatsVotesEvidenceStatesSearchesAndFailures() {
        List<TurnRecord> history = new ArrayList<>(fourTurns());
        history.add(new TurnRecord(UUID.randomUUID(), 5, null, null,
                JSON.writeValueAsString(List.of(Map.of("id", "call_5", "name", "evidence_search",
                        "arguments", "{\"revisionId\":\"bad\"}", "ordinal", 0))), null,
                List.of(new ToolResultRecord(0, "evidence_search", "FAILED_FINAL", "{\"revisionId\":\"bad\"}",
                        "{\"ok\": false, \"tool\": \"evidence_search\", \"error\": \"VALIDATION_FAILED\"}"))));

        String ledger = (String) assemble(history, UNLIMITED, null).messages().get(2).get("content");

        assertThat(ledger).startsWith("Fact ledger").contains(
                "revision " + REV + ": open issues 1, active evidence 5",
                "poll " + POLL + " (PURCHASE_INTENT) \"开售后会买吗？\": 会买 2, 不会买 1 (total 3)",
                "verified valid by evidence_verify: " + E1,
                "returned by tools, not verified: " + E2 + ", " + E3,
                "revision " + REV + " \"掉毛\": 2 hit(s) (turn 2)",
                "evidence_search {\"revisionId\":\"bad\"}: VALIDATION_FAILED (turn 5)");
    }

    @Test
    void theLatestStatsForARevisionReplaceEarlierOnes() {
        List<TurnRecord> history = List.of(
                toolTurn(1, "survey_get_stats", "{\"revisionId\":\"" + REV + "\"}", stats(1, 1)),
                toolTurn(2, "survey_get_stats", "{\"revisionId\":\"" + REV + "\"}", stats(3, 1)));
        String ledger = (String) assemble(history, UNLIMITED, null).messages().get(2).get("content");
        assertThat(ledger).contains("会买 3, 不会买 1 (total 4)").doesNotContain("total 2");
    }

    @Test
    void theLastTwoTurnsAreVerbatimAndOlderOnesAreSummarizedWithEveryEvidenceId() {
        BuiltContext context = assemble(fourTurns(), UNLIMITED, null);

        List<Object> toolIds = context.messages().stream().filter(m -> "tool".equals(m.get("role")))
                .map(m -> m.get("tool_call_id")).toList();
        assertThat(toolIds).containsExactly("call_3", "call_4");
        String card = (String) context.messages().get(3).get("content");
        assertThat(card).startsWith("Earlier turns").contains("Turn 1:", "Turn 2:", E1.toString(), E2.toString(),
                "opinion about").doesNotContain("Turn 3:");
        assertThat(context.evidenceRefs()).containsExactly(E1, E2, E3);
        assertThat(context.layers()).containsEntry("summarizedTurns", List.of(1, 2))
                .containsEntry("verbatimTurns", List.of(3, 4)).containsEntry("trimLevel", 0);
        assertThat(context.omitted()).isEqualTo("summarized turns 1,2");
        assertPaired(context);
    }

    @Test
    void aCorrectedAnswerIsReplayedInFullWithItsCorrection() {
        List<TurnRecord> history = new ArrayList<>(fourTurns());
        String full = "{\"summary\":\"" + "x".repeat(2000) + "\"}";
        history.add(new TurnRecord(UUID.randomUUID(), 5, full.substring(0, 900), full, "[]", "Fix the poll numbers",
                List.of()));

        List<Map<String, Object>> messages = assemble(history, UNLIMITED, null).messages();

        assertThat(messages.subList(messages.size() - 2, messages.size())).containsExactly(
                Map.of("role", "assistant", "content", full),
                Map.of("role", "user", "content", "Fix the poll numbers"));
    }

    @Test
    void aNoticeComesLast() {
        List<Map<String, Object>> messages = assemble(fourTurns(), UNLIMITED, "Turn 5 of 8.").messages();
        assertThat(messages.get(messages.size() - 1)).isEqualTo(Map.of("role", "user", "content", "Turn 5 of 8."));
    }

    @Test
    void overBudgetTheSummaryTextsGoFirstThenTheVerbatimTurnsButNeverAnEvidenceId() {
        BuiltContext full = assemble(fourTurns(), UNLIMITED, null);
        int fullTotal = (Integer) full.layers().get("total");

        BuiltContext compact = assemble(fourTurns(), fullTotal - 1, null);
        assertThat(compact.layers()).containsEntry("trimLevel", 1);
        // the summary card keeps tool, arguments and IDs only; the verbatim turns are untouched
        assertThat((String) compact.messages().get(3).get("content")).startsWith("Earlier turns")
                .doesNotContain("opinion about").contains(E1.toString(), E2.toString());
        assertThat((Integer) compact.layers().get("total")).isLessThanOrEqualTo(fullTotal - 1);
        assertPaired(compact);

        int compactTotal = (Integer) compact.layers().get("total");
        BuiltContext tighter = assemble(fourTurns(), compactTotal - 1, null);
        assertThat((Integer) tighter.layers().get("trimLevel")).isGreaterThanOrEqualTo(2);
        assertThat(tighter.layers()).containsEntry("verbatimTurns",
                (Integer) tighter.layers().get("trimLevel") == 2 ? List.of(4) : List.of());
        assertThat(text(tighter)).contains(E1.toString(), E2.toString(), E3.toString());
        assertThat(tighter.omitted()).contains("recent turns summarized for the budget");
        assertPaired(tighter);

        BuiltContext smallest = assemble(fourTurns(), (Integer) tighter.layers().get("total") - 1, null);
        assertThat(smallest.layers()).containsEntry("trimLevel", 3).containsEntry("verbatimTurns", List.of());
        assertThat(smallest.messages()).noneMatch(m -> "tool".equals(m.get("role")));
        assertThat(text(smallest)).contains(E1.toString(), E2.toString(), E3.toString(), "会买 2, 不会买 1");
    }

    @Test
    void whenEvenTheNeverCutPartDoesNotFitTheBudgetIsExceeded() {
        assertThatThrownBy(() -> assemble(fourTurns(), 1, null))
                .isInstanceOf(LayeredContext.BudgetExceeded.class);
    }

    @Test
    void theRequestIncludingSchemasAndOutputReserveMustFit() {
        int p0 = (Integer) assembleSmallest().layers().get("total");
        assertThatThrownBy(() -> assemble(fourTurns(), p0 - 1, null))
                .isInstanceOf(LayeredContext.BudgetExceeded.class)
                .hasMessageContaining("budget " + (p0 - 1));
        int tokens = (Integer) ((Map<?, ?>) assembleSmallest().layers().get("tokens")).get("outputReserve");
        assertThat(tokens).isEqualTo(800);
    }

    private static BuiltContext assembleSmallest() {
        int budget = UNLIMITED;
        BuiltContext last = assemble(fourTurns(), budget, null);
        while (true) {
            try {
                last = assemble(fourTurns(), (Integer) last.layers().get("total") - 1, null);
            } catch (LayeredContext.BudgetExceeded ex) {
                return last;
            }
        }
    }

    /** Every tool message answers a call of the assistant message right before the tool messages. */
    private static void assertPaired(BuiltContext context) {
        Set<Object> open = new HashSet<>();
        for (Map<String, Object> message : context.messages()) {
            if ("assistant".equals(message.get("role"))) {
                open.clear();
                if (message.get("tool_calls") instanceof List<?> calls) {
                    calls.forEach(c -> open.add(((Map<?, ?>) c).get("id")));
                }
            } else if ("tool".equals(message.get("role"))) {
                assertThat(open).contains(message.get("tool_call_id"));
            } else {
                open.clear();
            }
        }
    }
}
