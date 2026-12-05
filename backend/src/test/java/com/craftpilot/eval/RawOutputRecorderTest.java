package com.craftpilot.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;

import com.craftpilot.runtime.model.ChatModelGateway;
import com.craftpilot.runtime.model.ChatModelGateway.InferResult;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

/**
 * Runs in the default build. The eval runner keeps each model response's raw text (the database keeps only 900
 * characters) so that parse failures can be diagnosed from raw_final_content. S4-6 added an infer overload with
 * tool_choice and the research loop moved to it; the recorder still hooked the old overload, so S4 recorded nothing.
 */
class RawOutputRecorderTest {
    private static final UUID MERCHANT = UUID.randomUUID();
    private static final List<Map<String, Object>> MESSAGES = List.of(Map.of("role", "user", "content", "hi"));

    @Test
    void recordsTheResearchLoopsCallWithToolChoice() {
        Map<UUID, String> raw = new ConcurrentHashMap<>();
        ChatModelGateway chat = recorded(raw, "not json {");

        InferResult result = chat.infer(MERCHANT, MESSAGES, List.of(), 900, Map.of("type", "json_schema"), "none");

        assertThat(raw).containsEntry(result.modelCallId(), "not json {");
    }

    @Test
    void recordsTheShorterOverloadsThatDelegateToIt() {
        Map<UUID, String> raw = new ConcurrentHashMap<>();
        ChatModelGateway chat = recorded(raw, "worker answer");

        InferResult supervisor = chat.infer(MERCHANT, MESSAGES, List.of(), 600);
        InferResult external = chat.infer(MERCHANT, MESSAGES, List.of(), 900, null);

        assertThat(raw).containsEntry(supervisor.modelCallId(), "worker answer")
                .containsEntry(external.modelCallId(), "worker answer");
    }

    @Test
    void aResponseWithoutTextIsNotRecorded() {
        Map<UUID, String> raw = new ConcurrentHashMap<>();
        ChatModelGateway chat = recorded(raw, null);

        chat.infer(MERCHANT, MESSAGES, List.of(), 900, null, "auto");

        assertThat(raw).isEmpty();
    }

    /** The real shorter overloads delegate as in production; the provider call is replaced by a fixed answer. */
    private static ChatModelGateway recorded(Map<UUID, String> raw, String content) {
        ChatModelGateway chat = mock(ChatModelGateway.class);
        doCallRealMethod().when(chat).infer(any(), any(), any(), anyInt());
        doCallRealMethod().when(chat).infer(any(), any(), any(), anyInt(), any());
        EvalOutput.recordRawOutputs(chat, raw, call -> new InferResult(UUID.randomUUID(), "stop", content,
                List.of(), 10, 5, null, "PROVIDER", null));
        return chat;
    }
}
