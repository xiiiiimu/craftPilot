package com.craftpilot.runtime.context;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.runtime.context.ContextBuilder.ToolResultRecord;
import com.craftpilot.runtime.context.ContextBuilder.TurnRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/** round4-todo 6/8: the legacy layout (system, task, last 6 turns) without a database. */
class ContextBuilderTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    static TurnRecord turn(int no, String text, List<String[]> calls, List<ToolResultRecord> results,
                           String feedback) {
        List<Map<String, Object>> batch = new ArrayList<>();
        for (int i = 0; i < calls.size(); i++) {
            batch.add(Map.of("id", calls.get(i)[0], "name", calls.get(i)[1], "arguments", calls.get(i)[2],
                    "ordinal", i));
        }
        return new TurnRecord(UUID.randomUUID(), no, text, text, JSON.writeValueAsString(batch), feedback, results);
    }

    static ToolResultRecord result(int ordinal, String callId, String body) {
        return new ToolResultRecord(ordinal, "t", "SUCCEEDED", "{}", body);
    }

    static List<Map<String, Object>> render(TurnRecord... turns) {
        return ContextBuilder.legacyMessages(JSON, "SYS", "TASK", List.of(turns));
    }

    @Test
    void firstTurnIsTheSystemPromptAndTheTaskMessage() {
        assertThat(render()).containsExactly(
                Map.of("role", "system", "content", "SYS"), Map.of("role", "user", "content", "TASK"));
    }

    @Test
    void aToolTurnIsTheAssistantCallsFollowedByOneToolMessagePerCallInOrdinalOrder() {
        var messages = render(turn(1, "checking",
                List.of(new String[] {"a", "survey_get_stats", "{\"x\":1}"}, new String[] {"b", "evidence_search", "{}"}),
                List.of(result(0, "a", "{\"ok\": true}"), result(1, "b", "{\"hits\": []}")), null));

        assertThat(messages).hasSize(5);
        assertThat(messages.get(2)).containsEntry("role", "assistant").containsEntry("content", "checking");
        @SuppressWarnings("unchecked")
        var calls = (List<Map<String, Object>>) messages.get(2).get("tool_calls");
        assertThat(calls).extracting(c -> c.get("id")).containsExactly("a", "b");
        assertThat(calls.get(0)).containsEntry("type", "function")
                .containsEntry("function", Map.of("name", "survey_get_stats", "arguments", "{\"x\":1}"));
        assertThat(messages.subList(3, 5)).containsExactly(
                Map.of("role", "tool", "tool_call_id", "a", "content", "{\"ok\": true}"),
                Map.of("role", "tool", "tool_call_id", "b", "content", "{\"hits\": []}"));
    }

    @Test
    void blankOrMissingTextIsLeftOutOfAToolTurn() {
        for (String text : new String[] {null, "", "  ", "null"}) {
            var messages = render(turn(1, text, List.<String[]>of(new String[] {"a", "t", "{}"}),
                    List.of(result(0, "a", "{}")), null));
            assertThat(messages.get(2)).doesNotContainKey("content");
        }
    }

    @Test
    void aFinalAnswerTurnAddsNothingUnlessItWasCorrected() {
        assertThat(render(turn(1, "{\"recommendation\":\"PRODUCE\"}", List.of(), List.of(), null))).hasSize(2);
    }

    @Test
    void aCorrectedAnswerIsReplayedInFullFollowedByTheCorrection() {
        String full = "{\"summary\":\"" + "x".repeat(2000) + "\"}";
        TurnRecord corrected = new TurnRecord(UUID.randomUUID(), 1, full.substring(0, 900), full, "[]",
                "Fix the poll numbers", List.of());

        assertThat(render(corrected).subList(2, 4)).containsExactly(
                Map.of("role", "assistant", "content", full),
                Map.of("role", "user", "content", "Fix the poll numbers"));
    }

    @Test
    void onlyTheLastSixTurnsAreKept() {
        List<TurnRecord> turns = new ArrayList<>();
        for (int i = 1; i <= 9; i++) {
            turns.add(turn(i, null, List.<String[]>of(new String[] {"c" + i, "t", "{}"}),
                    List.of(result(0, "c" + i, "{}")), null));
        }
        var ids = ContextBuilder.legacyMessages(JSON, "SYS", "TASK", turns).stream()
                .filter(m -> "tool".equals(m.get("role"))).map(m -> m.get("tool_call_id")).toList();
        assertThat(ids).containsExactly("c4", "c5", "c6", "c7", "c8", "c9");
    }

    // round4-todo 8: every tool message answers a call in the assistant message right before it

    @Test
    void anUnreadableToolBatchKeepsTheTextButSendsNoToolMessages() {
        TurnRecord broken = new TurnRecord(UUID.randomUUID(), 1, "looking", "looking", "[not json",
                null, List.of(result(0, "a", "{}")));

        assertThat(render(broken).subList(2, render(broken).size())).containsExactly(
                Map.of("role", "assistant", "content", "looking"));
    }

    @Test
    void aCallThatNeverGotAResultIsLeftOutAndResultsArePairedByOrdinal() {
        // the run stopped after the first of two calls (e.g. a crash or a lost lease)
        var messages = render(turn(1, null,
                List.of(new String[] {"a", "t", "{}"}, new String[] {"b", "t", "{}"}),
                List.of(result(0, "a", "{\"n\": 1}")), null));

        @SuppressWarnings("unchecked")
        var calls = (List<Map<String, Object>>) messages.get(2).get("tool_calls");
        assertThat(calls).extracting(c -> c.get("id")).containsExactly("a");
        assertThat(messages.subList(3, messages.size())).containsExactly(
                Map.of("role", "tool", "tool_call_id", "a", "content", "{\"n\": 1}"));
    }

    @Test
    void aToolTurnWhoseCallsAllLackResultsFallsBackToItsText() {
        var messages = render(turn(1, "planning", List.<String[]>of(new String[] {"a", "t", "{}"}), List.of(), null));
        assertThat(messages.subList(2, messages.size())).containsExactly(
                Map.of("role", "assistant", "content", "planning"));
    }

    @Test
    void aResultRecordedTwiceIsSentOnce() {
        var messages = render(turn(1, null, List.<String[]>of(new String[] {"a", "t", "{}"}),
                List.of(result(0, "a", "{}"), result(0, "a", "{}")), null));
        assertThat(messages.stream().filter(m -> "tool".equals(m.get("role")))).hasSize(1);
    }

    @Test
    void theContextModeIsLegacyOrLayeredAndAnythingElseIsRefused() {
        assertThat(ContextBuilder.contextMode(" Layered ")).isEqualTo("layered");
        assertThat(ContextBuilder.contextMode("legacy")).isEqualTo("legacy");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ContextBuilder.contextMode("compact"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("craftpilot.runtime.context-mode");
    }
}
