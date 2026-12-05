package com.craftpilot.runtime.workflow;

import com.craftpilot.evidence.EvidenceDtos.EvidenceVerifyRequest;
import com.craftpilot.evidence.EvidenceService;
import com.craftpilot.runtime.checkpoint.CheckpointService;
import com.craftpilot.runtime.metrics.RuntimeMetrics;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The checks a research final answer must pass, in order: parse, recommendation, consistency (when
 * {@code craftpilot.runtime.final-consistency-check} is on), evidence (ticket scope). Shared by {@link AgentLoop} and,
 * later, the external-worker final endpoint (S1-5), so both paths judge answers with the same code.
 *
 * <p>The validator records what the checks themselves record (parse / consistency metrics, the correction on the
 * turn, FINAL_CONSISTENCY events) but never changes the run's state: the caller fails, retries or succeeds the run
 * according to the {@link Outcome}.
 */
@Component
public class FinalAnswerValidator {
    private static final Pattern UUID_RE = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    /** The only recommendations a final answer may carry; anything else fails the run (INVALID_RECOMMENDATION). */
    public static final List<String> RECOMMENDATIONS = List.of("PRODUCE", "REVISE", "TRIAL", "HOLD");

    /** Result of {@link #validate}. */
    public sealed interface Outcome {
        /** All checks passed; {@code finalOutput} carries only the verified evidence ids. */
        record Accepted(Map<String, Object> finalOutput) implements Outcome {}

        /** First inconsistent answer: the correction is stored on the turn; the model gets one more turn. */
        record Retry() implements Outcome {}

        /** The run fails with {@code reason} as terminal_reason. */
        record Rejected(String reason) implements Outcome {}
    }

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final CheckpointService checkpoints;
    private final EvidenceService evidence;
    private final RuntimeMetrics metrics;
    /** Round 3: check pollReadings / concerns against the tool results, one corrective turn (default off). */
    private final boolean finalConsistencyCheck;

    public FinalAnswerValidator(JdbcClient jdbc, ObjectMapper mapper, CheckpointService checkpoints,
                                EvidenceService evidence, RuntimeMetrics metrics,
                                @Value("${craftpilot.runtime.final-consistency-check:false}")
                                boolean finalConsistencyCheck) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.checkpoints = checkpoints;
        this.evidence = evidence;
        this.metrics = metrics;
        this.finalConsistencyCheck = finalConsistencyCheck;
    }

    /**
     * Validates the content of a final-answer turn ({@code turnId}). {@code loop} is the metrics label
     * ({@code research}).
     */
    public Outcome validate(String loop, UUID actor, UUID merchant, UUID surveyId, UUID runId, UUID ticketId,
                            UUID turnId, String content) {
        Map<String, Object> finalOutput = parseFinal(loop, content);
        if (finalOutput == null) {
            return new Outcome.Rejected("FINAL_PARSE_FAILED");
        }
        if (!RECOMMENDATIONS.contains(finalOutput.get("recommendation"))) {
            return new Outcome.Rejected("INVALID_RECOMMENDATION");
        }
        if (finalConsistencyCheck) {
            Outcome consistency = consistent(loop, merchant, surveyId, runId, turnId, finalOutput);
            if (consistency != null) {
                return consistency;
            }
        }
        List<UUID> claimed = extractEvidenceIds(finalOutput, content);
        boolean malformedIds = Boolean.TRUE.equals(finalOutput.remove("malformedEvidenceIds"));
        var verified = evidence.verifyForTicket(actor, merchant, surveyId, ticketId,
                new EvidenceVerifyRequest(claimed));
        if (malformedIds || !verified.invalidIds().isEmpty() || claimed.isEmpty()) {
            return new Outcome.Rejected("EVIDENCE_VALIDATION_FAILED");
        }
        finalOutput.put("evidenceIds", verified.validIds());
        return new Outcome.Accepted(finalOutput);
    }

    /**
     * Parses the final answer, or returns {@code null} when there is no JSON object or it has no textual
     * recommendation; the caller fails the run with FINAL_PARSE_FAILED instead of assuming HOLD. Evidence ids that
     * are not UUIDs are flagged ({@code malformedEvidenceIds}) so they fail evidence validation, not parsing.
     */
    private Map<String, Object> parseFinal(String loop, String content) {
        JsonNode node = null;
        if (content != null) {
            // Structured output makes the whole content one JSON object; the brace scan stays as a fallback for
            // providers that ignore response_format.
            int start = content.indexOf('{');
            int end = content.lastIndexOf('}');
            if (start >= 0 && end > start) {
                try {
                    node = mapper.readTree(content.substring(start, end + 1));
                } catch (Exception ignored) {
                    node = null;
                }
            }
        }
        if (node == null || !node.isObject() || !node.path("recommendation").isString()) {
            metrics.finalParse(loop, false);
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("recommendation", node.path("recommendation").asText());
        out.put("summary", node.path("summary").asText(content));
        List<UUID> ids = new ArrayList<>();
        boolean malformed = false;
        if (node.path("evidenceIds").isArray()) {
            for (JsonNode n : node.path("evidenceIds")) {
                try {
                    ids.add(UUID.fromString(n.asText()));
                } catch (IllegalArgumentException ex) {
                    malformed = true;
                }
            }
        }
        out.put("evidenceIds", ids);
        // round 3 structured fields, kept as given (checked only when the consistency check is on)
        for (String key : List.of("pollReadings", "concerns")) {
            if (node.path(key).isArray()) {
                out.put(key, mapper.convertValue(node.path(key), List.class));
            }
        }
        if (malformed) {
            out.put("malformedEvidenceIds", true);
        }
        metrics.finalParse(loop, true);
        return out;
    }

    /**
     * Round 3 consistency check. Returns {@code null} when the answer may proceed to evidence validation. On the
     * first inconsistent answer it stores the correction on this turn (shown to the model by the next context build)
     * and returns {@link Outcome.Retry}; on a second one it returns INCONSISTENT_FINAL. The outcome is recorded as a
     * FINAL_CONSISTENCY runtime event: PASSED, CORRECTED_SAME_RECOMMENDATION (only the numbers changed),
     * CORRECTED_CHANGED_RECOMMENDATION (the conclusion changed too) or FAILED.
     */
    private Outcome consistent(String loop, UUID merchant, UUID surveyId, UUID runId, UUID turnId,
                               Map<String, Object> finalOutput) {
        JsonNode answer = mapper.valueToTree(finalOutput);
        List<String> problems = FinalConsistencyCheck.check(answer, seenPolls(merchant, runId),
                concernAuthors(merchant, surveyId, FinalConsistencyCheck.concernEvidenceIds(answer)));
        String recommendation = String.valueOf(finalOutput.get("recommendation"));
        String firstRecommendation = jdbc.sql("""
                SELECT consistency_feedback ->> 'firstRecommendation' FROM agent_turn
                WHERE merchant_id = :m AND run_id = :run AND consistency_feedback IS NOT NULL
                ORDER BY turn_no LIMIT 1
                """).param("m", merchant).param("run", runId).query(String.class).optional().orElse(null);
        boolean retried = firstRecommendation != null;

        if (!problems.isEmpty() && !retried) {
            Map<String, Object> feedback = new LinkedHashMap<>();
            feedback.put("message", correction(problems));
            feedback.put("firstRecommendation", recommendation);
            feedback.put("problems", problems);
            jdbc.sql("""
                    UPDATE agent_turn SET consistency_feedback = CAST(:feedback AS jsonb)
                    WHERE merchant_id = :m AND id = :id
                    """).param("m", merchant).param("id", turnId).param("feedback", write(feedback)).update();
            checkpoints.appendEvent(merchant, surveyId, runId, "FINAL_CONSISTENCY_RETRY", Map.of(
                    "firstRecommendation", recommendation, "problems", problems));
            metrics.finalConsistency(loop, "RETRY");
            return new Outcome.Retry();
        }
        String outcome = !problems.isEmpty() ? "FAILED"
                : !retried ? "PASSED"
                : firstRecommendation.equals(recommendation) ? "CORRECTED_SAME_RECOMMENDATION"
                : "CORRECTED_CHANGED_RECOMMENDATION";
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("outcome", outcome);
        event.put("recommendation", recommendation);
        if (retried) {
            event.put("firstRecommendation", firstRecommendation);
        }
        event.put("problems", problems);
        checkpoints.appendEvent(merchant, surveyId, runId, "FINAL_CONSISTENCY", event);
        metrics.finalConsistency(loop, outcome);
        if (!problems.isEmpty()) {
            return new Outcome.Rejected("INCONSISTENT_FINAL");
        }
        return null;
    }

    private static String correction(List<String> problems) {
        StringBuilder text = new StringBuilder(
                "Your final answer failed the consistency check and was not accepted:");
        for (String problem : problems) {
            text.append("\n- ").append(problem);
        }
        return text.append("\nRe-read the survey_get_stats result and the evidence, fix pollReadings and concerns, ")
                .append("make sure the recommendation and summary follow from the corrected numbers, and return the ")
                .append("complete final JSON object again.").toString();
    }

    /** Polls returned by this run's successful survey_get_stats calls; a later result for the same poll wins. */
    private List<JsonNode> seenPolls(UUID merchant, UUID runId) {
        Map<String, JsonNode> polls = new LinkedHashMap<>();
        for (String body : jdbc.sql("""
                SELECT result_json::text FROM tool_invocation
                WHERE merchant_id = :m AND run_id = :run AND tool_name = 'survey_get_stats'
                  AND status = 'SUCCEEDED' AND result_json IS NOT NULL
                ORDER BY created_at, ordinal
                """).param("m", merchant).param("run", runId).query(String.class).list()) {
            for (JsonNode poll : mapper.readTree(body).path("polls")) {
                polls.put(poll.path("pollId").asText(), poll);
            }
        }
        return new ArrayList<>(polls.values());
    }

    /** Author of each cited opinion evidence of this survey (other evidence has no author and is left out). */
    private Map<UUID, UUID> concernAuthors(UUID merchant, UUID surveyId, List<UUID> evidenceIds) {
        if (evidenceIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, UUID> authors = new HashMap<>();
        jdbc.sql("""
                SELECT e.id, o.author_id FROM evidence_ref e
                JOIN feedback_opinion o ON o.merchant_id = e.merchant_id AND o.id = e.source_id
                WHERE e.merchant_id = :m AND e.survey_id = :survey AND e.source_type = 'FEEDBACK_OPINION'
                  AND e.visibility = 'ACTIVE' AND e.id IN (:ids)
                """).param("m", merchant).param("survey", surveyId).param("ids", List.copyOf(Set.copyOf(evidenceIds)))
                .query((rs, i) -> Map.entry(rs.getObject("id", UUID.class), rs.getObject("author_id", UUID.class)))
                .list().forEach(e -> authors.put(e.getKey(), e.getValue()));
        return authors;
    }

    private List<UUID> extractEvidenceIds(Map<String, Object> finalOutput, String content) {
        Object raw = finalOutput.get("evidenceIds");
        List<UUID> ids = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof UUID u) {
                    ids.add(u);
                } else if (o != null) {
                    try {
                        ids.add(UUID.fromString(o.toString()));
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        if (ids.isEmpty() && content != null) {
            Matcher m = UUID_RE.matcher(content);
            while (m.find()) {
                ids.add(UUID.fromString(m.group()));
            }
        }
        return ids.stream().distinct().toList();
    }

    private String write(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
