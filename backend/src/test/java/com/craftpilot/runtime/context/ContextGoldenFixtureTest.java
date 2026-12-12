package com.craftpilot.runtime.context;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.runtime.context.ContextBuilder.ToolResultRecord;
import com.craftpilot.runtime.context.ContextBuilder.TurnRecord;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * U4-2: the legacy layout of the Java loop must render the shared golden transcripts exactly as the agent platform
 * does ({@code agent-platform/tests/test_context_equivalence.py} checks the Python port against the same file).
 */
class ContextGoldenFixtureTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path FIXTURE = Path.of("..", "agent-platform", "tests", "fixtures", "context_golden.json");

    @Test
    void theJavaRendererMatchesEveryGoldenTranscript() throws Exception {
        JsonNode root = JSON.readTree(Files.readString(FIXTURE));
        String instructions = root.get("instructions").asString();
        String task = root.get("task").asString();
        assertThat(root.get("cases").size()).isGreaterThanOrEqualTo(5);
        for (JsonNode c : root.get("cases")) {
            List<TurnRecord> turns = new ArrayList<>();
            for (JsonNode t : c.get("turns")) {
                List<ToolResultRecord> results = new ArrayList<>();
                for (JsonNode r : t.get("results")) {
                    results.add(new ToolResultRecord(r.get("ordinal").asInt(), r.get("toolName").asString(),
                            r.get("status").asString(), text(r.get("args")), text(r.get("body"))));
                }
                turns.add(new TurnRecord(UUID.randomUUID(), t.get("turnNo").asInt(), text(t.get("summary")),
                        text(t.get("content")), text(t.get("toolsJson")), text(t.get("feedback")), results));
            }
            JsonNode rendered = JSON.valueToTree(ContextBuilder.legacyMessages(JSON, instructions, task, turns));
            assertThat(rendered).as(c.get("name").asString()).isEqualTo(c.get("expected"));
        }
    }

    private static String text(JsonNode node) {
        return node == null || node.isNull() ? null : node.asString();
    }
}
