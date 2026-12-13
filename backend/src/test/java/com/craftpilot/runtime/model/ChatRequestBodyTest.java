package com.craftpilot.runtime.model;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.runtime.workflow.AgentLoop;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ChatRequestBodyTest {
    @Test
    void researchTurnIncludesTemperatureAndAlwaysSendsTools() {
        Map<String, Object> body = ChatModelGateway.chatRequestBody(
                "gpt-4o-mini",
                List.of(Map.of("role", "user", "content", "hi")),
                List.of(Map.of("type", "function", "function", Map.of("name", "evidence_search"))),
                "auto", 800, null);
        assertThat(body.keySet()).containsExactly(
                "model", "messages", "tools", "tool_choice", "temperature", "max_tokens");
        assertThat(body.get("temperature")).isEqualTo(0.1);
        assertThat(body).doesNotContainKeys("top_p", "seed", "parallel_tool_calls");
    }

    @Test
    void parseRepairSendsEmptyToolsNoneChoiceAndResponseFormat() {
        Map<String, Object> body = ChatModelGateway.chatRequestBody(
                "gpt-4o-mini",
                List.of(Map.of("role", "user", "content", "fix")),
                List.of(), "none", 800, AgentLoop.FINAL_FORMAT);
        assertThat(body.get("tools")).isEqualTo(List.of());
        assertThat(body.get("tool_choice")).isEqualTo("none");
        assertThat(body.get("temperature")).isEqualTo(0.1);
        assertThat(body.get("response_format")).isEqualTo(AgentLoop.FINAL_FORMAT);
    }
}
