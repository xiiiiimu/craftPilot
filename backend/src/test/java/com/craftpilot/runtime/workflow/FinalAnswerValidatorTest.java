package com.craftpilot.runtime.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.craftpilot.runtime.business.BusinessPort;
import com.craftpilot.runtime.business.BusinessPort.EvidenceCheck;
import com.craftpilot.runtime.business.BusinessScope;
import com.craftpilot.runtime.checkpoint.CheckpointService;
import com.craftpilot.runtime.metrics.RuntimeMetrics;
import com.craftpilot.runtime.workflow.FinalAnswerValidator.Outcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

/**
 * S1-1: the final-answer checks, moved out of {@link AgentLoop} unchanged so the external-worker final endpoint can
 * reuse them. Stages in order: parse, recommendation, consistency (when on; covered with a database by
 * FinalConsistencyTest), evidence. These cases pin the behavior of the stages that need no database.
 */
class FinalAnswerValidatorTest {
    private static final UUID ACTOR = UUID.randomUUID();
    private static final UUID MERCHANT = UUID.randomUUID();
    private static final UUID SURVEY = UUID.randomUUID();
    private static final UUID RUN = UUID.randomUUID();
    private static final UUID TICKET = UUID.randomUUID();
    private static final UUID TURN = UUID.randomUUID();
    private static final UUID E1 = UUID.randomUUID();
    private static final UUID E2 = UUID.randomUUID();

    private static final BusinessScope SCOPE = new BusinessScope(MERCHANT, SURVEY, TICKET, RUN, List.of(), ACTOR);

    private BusinessPort evidence;
    private CheckpointService checkpoints;
    private SimpleMeterRegistry registry;
    private FinalAnswerValidator validator;

    @BeforeEach
    void setUp() {
        evidence = mock(BusinessPort.class);
        checkpoints = mock(CheckpointService.class);
        registry = new SimpleMeterRegistry();
        validator = new FinalAnswerValidator(mock(JdbcClient.class), new ObjectMapper(),
                checkpoints, evidence, new RuntimeMetrics(registry), false);
    }

    private Outcome validate(String content) {
        return validator.validate("research", ACTOR, MERCHANT, SURVEY, RUN, TICKET, TURN, content);
    }

    private void evidenceValid(UUID... ids) {
        when(evidence.verifyEvidenceBatch(eq(SCOPE), any()))
                .thenAnswer(inv -> {
                    List<UUID> asked = inv.<List<UUID>>getArgument(1);
                    List<UUID> valid = asked.stream().filter(List.of(ids)::contains).toList();
                    List<UUID> invalid = asked.stream().filter(id -> !List.of(ids).contains(id)).toList();
                    return new EvidenceCheck(valid, invalid);
                });
    }

    private double parseCount(String outcome) {
        return registry.counter("craftpilot.agent.final.parse", "loop", "research", "outcome", outcome).count();
    }

    @Test
    void noJsonObjectIsAParseFailure() {
        assertThat(validate("I think we should produce it.")).isEqualTo(new Outcome.Rejected("FINAL_PARSE_FAILED"));
        assertThat(validate(null)).isEqualTo(new Outcome.Rejected("FINAL_PARSE_FAILED"));
        assertThat(parseCount("fallback")).isEqualTo(2);
        verify(evidence, never()).verifyEvidenceBatch(any(), any());
    }

    @Test
    void recommendationThatIsNotTextIsAParseFailure() {
        assertThat(validate("{\"recommendation\": 3, \"evidenceIds\": []}"))
                .isEqualTo(new Outcome.Rejected("FINAL_PARSE_FAILED"));
    }

    @Test
    void unknownRecommendationIsRejected() {
        assertThat(validate("{\"recommendation\": \"MAYBE\", \"evidenceIds\": [\"" + E1 + "\"]}"))
                .isEqualTo(new Outcome.Rejected("INVALID_RECOMMENDATION"));
        assertThat(parseCount("parsed")).isEqualTo(1);
        verify(evidence, never()).verifyEvidenceBatch(any(), any());
    }

    @Test
    void evidenceIdThatIsNotAUuidFailsEvidenceValidationEvenIfTheRestIsValid() {
        evidenceValid(E1);
        assertThat(validate("{\"recommendation\": \"HOLD\", \"evidenceIds\": [\"" + E1 + "\", \"msg-3\"]}"))
                .isEqualTo(new Outcome.Rejected("EVIDENCE_VALIDATION_FAILED"));
    }

    @Test
    void answerWithoutAnyEvidenceFailsEvidenceValidation() {
        evidenceValid();
        assertThat(validate("{\"recommendation\": \"HOLD\", \"summary\": \"thin\", \"evidenceIds\": []}"))
                .isEqualTo(new Outcome.Rejected("EVIDENCE_VALIDATION_FAILED"));
    }

    @Test
    void evidenceOutsideTheTicketScopeFailsEvidenceValidation() {
        evidenceValid(E1);
        assertThat(validate("{\"recommendation\": \"REVISE\", \"evidenceIds\": [\"" + E1 + "\", \"" + E2 + "\"]}"))
                .isEqualTo(new Outcome.Rejected("EVIDENCE_VALIDATION_FAILED"));
    }

    @Test
    void evidenceValidationFailureRecordsEventWithFullFinalAnswer() {
        evidenceValid(E1);
        String content = "{\"recommendation\": \"REVISE\", \"summary\": \"out of scope\", \"evidenceIds\": [\""
                + E1 + "\", \"" + E2 + "\"]}";

        assertThat(validate(content)).isEqualTo(new Outcome.Rejected("EVIDENCE_VALIDATION_FAILED"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(checkpoints).appendEvent(eq(MERCHANT), eq(SURVEY), eq(RUN), eq("EVIDENCE_VALIDATION_FAILED"),
                payload.capture());
        Map<String, Object> event = payload.getValue();
        assertThat(event.get("claimed")).isEqualTo(List.of(E1.toString(), E2.toString()));
        assertThat(event.get("invalidIds")).isEqualTo(List.of(E2.toString()));
        assertThat(event.get("malformed")).isEqualTo(false);
        assertThat(event.get("finalAnswer")).isEqualTo(content);
        verify(checkpoints, never()).appendEvent(any(), any(), any(), eq("FINAL_ANSWER"), any());
    }

    @Test
    void acceptedAnswerKeepsItsFieldsAndCarriesTheVerifiedIds() {
        evidenceValid(E1, E2);
        String content = """
                Here is my answer:
                ```json
                {"recommendation": "REVISE", "summary": "fabric too stiff",
                 "evidenceIds": ["%s", "%s", "%s"],
                 "pollReadings": [{"pollId": "p", "option": "会买", "votes": 2, "total": 3}], "concerns": []}
                ```""".formatted(E1, E2, E1);

        Outcome outcome = validate(content);

        assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
        Map<String, Object> out = ((Outcome.Accepted) outcome).finalOutput();
        assertThat(out.get("recommendation")).isEqualTo("REVISE");
        assertThat(out.get("summary")).isEqualTo("fabric too stiff");
        assertThat(out.get("evidenceIds")).isEqualTo(List.of(E1, E2));
        assertThat(out).containsKeys("pollReadings", "concerns").doesNotContainKey("malformedEvidenceIds");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<UUID>> asked = ArgumentCaptor.forClass(List.class);
        verify(evidence).verifyEvidenceBatch(eq(SCOPE), asked.capture());
        assertThat(asked.getValue()).containsExactly(E1, E2); // duplicates removed before verifying
    }

    @Test
    void missingSummaryDefaultsToTheWholeContent() {
        evidenceValid(E1);
        String content = "{\"recommendation\": \"PRODUCE\", \"evidenceIds\": [\"" + E1 + "\"]}";
        Outcome outcome = validate(content);
        assertThat(((Outcome.Accepted) outcome).finalOutput().get("summary")).isEqualTo(content);
    }

    @Test
    void emptyEvidenceListFallsBackToUuidsWrittenInTheContent() {
        evidenceValid(E1);
        Outcome outcome = validate("{\"recommendation\": \"PRODUCE\", \"summary\": \"see " + E1
                + "\", \"evidenceIds\": []}");
        assertThat(((Outcome.Accepted) outcome).finalOutput().get("evidenceIds")).isEqualTo(List.of(E1));
    }
}
