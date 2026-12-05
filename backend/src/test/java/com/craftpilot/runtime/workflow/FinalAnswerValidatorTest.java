package com.craftpilot.runtime.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.craftpilot.evidence.EvidenceDtos.EvidenceVerifyRequest;
import com.craftpilot.evidence.EvidenceDtos.EvidenceVerifyResult;
import com.craftpilot.evidence.EvidenceService;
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

    private EvidenceService evidence;
    private SimpleMeterRegistry registry;
    private FinalAnswerValidator validator;

    @BeforeEach
    void setUp() {
        evidence = mock(EvidenceService.class);
        registry = new SimpleMeterRegistry();
        validator = new FinalAnswerValidator(mock(JdbcClient.class), new ObjectMapper(),
                mock(CheckpointService.class), evidence, new RuntimeMetrics(registry), false);
    }

    private Outcome validate(String content) {
        return validator.validate("research", ACTOR, MERCHANT, SURVEY, RUN, TICKET, TURN, content);
    }

    private void evidenceValid(UUID... ids) {
        when(evidence.verifyForTicket(eq(ACTOR), eq(MERCHANT), eq(SURVEY), eq(TICKET), any()))
                .thenAnswer(inv -> {
                    List<UUID> asked = inv.<EvidenceVerifyRequest>getArgument(4).evidenceIds();
                    List<UUID> valid = asked.stream().filter(List.of(ids)::contains).toList();
                    List<UUID> invalid = asked.stream().filter(id -> !List.of(ids).contains(id)).toList();
                    return new EvidenceVerifyResult(valid, invalid);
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
        verify(evidence, never()).verifyForTicket(any(), any(), any(), any(), any());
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
        verify(evidence, never()).verifyForTicket(any(), any(), any(), any(), any());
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
        ArgumentCaptor<EvidenceVerifyRequest> asked = ArgumentCaptor.forClass(EvidenceVerifyRequest.class);
        verify(evidence).verifyForTicket(eq(ACTOR), eq(MERCHANT), eq(SURVEY), eq(TICKET), asked.capture());
        assertThat(asked.getValue().evidenceIds()).containsExactly(E1, E2); // duplicates removed before verifying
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
