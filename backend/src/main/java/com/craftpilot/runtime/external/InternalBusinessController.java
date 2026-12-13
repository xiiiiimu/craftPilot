package com.craftpilot.runtime.external;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.runtime.business.BusinessPort;
import com.craftpilot.runtime.business.BusinessScope;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@link BusinessPort} over HTTP (U3-3, contract section 8), on the management port behind the service credential
 * ({@link InternalEndpointFilter}). Every method except {@code publishFollowup} also needs {@code X-Run-Token}: the
 * token is checked against {@code agent_run} like a tool call, and the scope (merchant, survey, ticket, run,
 * revisions) comes from the token only; merchant, survey or revision ids in a request body never widen it.
 * {@code publishFollowup} is authorized by the approved follow-up itself (contract 11.1).
 */
@RestController
@RequestMapping("/internal/v1/business")
public class InternalBusinessController {
    private static final List<String> RECOMMENDATIONS = List.of("PRODUCE", "REVISE", "TRIAL", "HOLD");

    public record RevisionRequest(UUID revisionId, String statsVersion) {}

    public record SearchRequest(UUID revisionId, String query, Integer topK) {}

    public record VerifyRequest(List<UUID> evidenceIds) {}

    public record ComparisonRequest(UUID comparisonId) {}

    public record FindComparisonRequest(UUID leftRevisionId, UUID rightRevisionId) {}

    public record SinceRequest(OffsetDateTime since) {}

    public record ReportRequest(Map<String, Object> content, List<UUID> evidenceIds) {}

    public record DecisionRequest(UUID reportId, UUID revisionId, String recommendation) {}

    public record ProposalRequest(String summary, String scopeType, String scopeKey, List<UUID> evidenceIds,
                                  String idempotencyKey) {}

    public record FollowupRequest(String question, List<String> options, UUID revisionId, String operationKey) {}

    public record PublishRequest(UUID merchantId, UUID publisherPrincipalId) {}

    private final BusinessPort business;
    private final RunTokenService tokens;
    private final ExternalRunService runs;
    private final TransactionTemplate tx;

    public InternalBusinessController(BusinessPort business, RunTokenService tokens, ExternalRunService runs,
                                      TransactionTemplate tx) {
        this.business = business;
        this.tokens = tokens;
        this.runs = runs;
        this.tx = tx;
    }

    // ------------------------------------------------------------------ reads

    @PostMapping("/sample:snapshot")
    Map<String, Object> sampleSnapshot(@RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false)
                                       String token, @RequestBody RevisionRequest request) {
        return business.getSampleSnapshot(scope(token), request.revisionId());
    }

    @PostMapping("/survey:stats")
    Map<String, Object> surveyStats(@RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false)
                                    String token, @RequestBody RevisionRequest request) {
        String version = request.statsVersion() == null || request.statsVersion().isBlank() ? "2"
                : request.statsVersion();
        return business.getSurveyStats(scope(token), request.revisionId(), version);
    }

    @PostMapping("/evidence:search")
    Map<String, Object> searchEvidence(@RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false)
                                       String token, @RequestBody SearchRequest request) {
        BusinessScope scope = scope(token);
        if (request.query() == null || request.query().isBlank()) {
            throw ApiFailure.invalid("Missing query");
        }
        return business.searchEvidence(scope, request.revisionId(), request.query(),
                request.topK() == null ? 5 : request.topK());
    }

    @PostMapping("/evidence:verify")
    Map<String, Object> verifyEvidence(@RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false)
                                       String token, @RequestBody VerifyRequest request) {
        BusinessScope scope = scope(token);
        List<UUID> ids = request.evidenceIds() == null ? List.of() : request.evidenceIds();
        var check = business.verifyEvidenceBatch(scope, ids);
        Map<String, Boolean> valid = new LinkedHashMap<>();
        for (UUID id : ids) {
            valid.put(id.toString(), check.validIds().contains(id));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("validIds", check.validIds());
        out.put("invalidIds", check.invalidIds());
        out.put("valid", valid);
        return out;
    }

    @PostMapping("/vision:comparison")
    Map<String, Object> visionComparison(@RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false)
                                         String token, @RequestBody ComparisonRequest request) {
        return business.getVisionComparison(scope(token), request.comparisonId());
    }

    @PostMapping("/vision:find-comparison")
    Map<String, Object> findVisionComparison(
            @RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false) String token,
            @RequestBody FindComparisonRequest request) {
        return business.findVisionComparison(scope(token), request.leftRevisionId(), request.rightRevisionId())
                .orElseThrow(ApiFailure::notFound);
    }

    @PostMapping("/memory:list")
    Map<String, Object> listMemory(@RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false)
                                   String token) {
        return Map.of("items", business.listActiveMemory(scope(token).merchantId()));
    }

    /** U4-3: the counts in the research task message (active evidence, open issues) of the token's survey. */
    @PostMapping("/survey:counts")
    Map<String, Object> surveyCounts(@RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false)
                                     String token) {
        BusinessScope scope = scope(token);
        BusinessPort.ResearchCounts counts = business.researchContextCounts(scope.merchantId(), scope.surveyId());
        return Map.of("activeEvidence", counts.activeEvidence(), "openIssues", counts.openIssues());
    }

    /** U5-1: CAS-freeze evidence watermark and return authorized revisions for the research snapshot. */
    @PostMapping("/research:freeze-scope")
    BusinessPort.ResearchScope freezeResearchScope(
            @RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false) String token) {
        return tx.execute(status -> business.freezeResearchScope(scope(token)));
    }

    @GetMapping("/surveys/{surveyId}/window")
    BusinessPort.ResearchWindow window(@RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false)
                                       String token, @PathVariable UUID surveyId) {
        BusinessScope scope = scope(token);
        if (!scope.surveyId().equals(surveyId)) {
            throw ApiFailure.forbidden();
        }
        return business.getSurveyResearchWindow(scope.merchantId(), surveyId).orElseThrow(ApiFailure::notFound);
    }

    @PostMapping("/evidence:since")
    Map<String, Object> evidenceSince(@RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false)
                                      String token, @RequestBody SinceRequest request) {
        BusinessScope scope = scope(token);
        if (request.since() == null) {
            throw ApiFailure.invalid("Missing since");
        }
        return Map.of("evidenceIds", business.listEvidenceSince(scope.merchantId(), scope.surveyId(),
                request.since()));
    }

    @GetMapping("/followups/{followupId}/feedback-count")
    Map<String, Object> feedbackCount(@RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false)
                                      String token, @PathVariable UUID followupId) {
        var count = business.countFollowupFeedback(scope(token).merchantId(), followupId);
        return Map.of("messageCount", count.messageCount(), "voteCount", count.voteCount(), "total", count.total());
    }

    // ------------------------------------------------------------------ write-backs

    @PostMapping("/reports")
    BusinessPort.ReportResult publishReport(@RequestHeader(name = InternalWorkerController.RUN_TOKEN, required = false)
                                            String token, @RequestBody ReportRequest request) {
        BusinessScope scope = scope(token);
        if (request.content() == null) {
            throw ApiFailure.invalid("Missing content");
        }
        List<UUID> evidenceIds = request.evidenceIds() == null ? List.of() : request.evidenceIds();
        if (!business.verifyEvidenceBatch(scope, evidenceIds).invalidIds().isEmpty()) {
            throw ApiFailure.conflict("EVIDENCE_INVALID", "Report evidence failed verification");
        }
        return tx.execute(status -> business.publishResearchReport(scope, request.content(), evidenceIds));
    }

    @PostMapping("/decisions")
    BusinessPort.DecisionResult requestDecision(@RequestHeader(name = InternalWorkerController.RUN_TOKEN,
            required = false) String token, @RequestBody DecisionRequest request) {
        BusinessScope scope = scope(token);
        if (request.reportId() == null || !RECOMMENDATIONS.contains(request.recommendation())) {
            throw ApiFailure.invalid("reportId and a known recommendation are required");
        }
        return tx.execute(status -> business.requestMerchantDecision(scope, request.reportId(), request.revisionId(),
                request.recommendation()));
    }

    @PostMapping("/memory/proposals")
    BusinessPort.ProposalResult proposeMemory(@RequestHeader(name = InternalWorkerController.RUN_TOKEN,
            required = false) String token, @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                              @RequestBody ProposalRequest request) {
        BusinessScope scope = scope(token);
        if (request.summary() == null || request.summary().isBlank() || request.scopeType() == null
                || request.scopeKey() == null) {
            throw ApiFailure.invalid("summary, scopeType and scopeKey are required");
        }
        String idempotencyKey = key != null && !key.isBlank() ? key : request.idempotencyKey();
        return tx.execute(status -> business.proposeMemory(scope, request.scopeType(), request.scopeKey(),
                request.summary(), request.evidenceIds(), idempotencyKey));
    }

    @PostMapping("/followups")
    BusinessPort.FollowupSubmission submitFollowup(@RequestHeader(name = InternalWorkerController.RUN_TOKEN,
            required = false) String token, @RequestBody FollowupRequest request) {
        BusinessScope scope = scope(token);
        String key = request.operationKey();
        if (key == null || !key.startsWith("followup:" + scope.runId() + ":") || key.length() > 200) {
            throw ApiFailure.invalid("operationKey must be followup:{runId}:...");
        }
        return tx.execute(status -> business.submitFollowup(scope, request.question(), request.options(),
                request.revisionId(), key));
    }

    @PostMapping("/followups/{followupId}:publish")
    BusinessPort.PublishedFollowup publishFollowup(@PathVariable UUID followupId,
                                                   @RequestBody PublishRequest request) {
        if (request.merchantId() == null) {
            throw ApiFailure.invalid("Missing merchantId");
        }
        return tx.execute(status -> business.publishFollowup(request.merchantId(), followupId,
                request.publisherPrincipalId()));
    }

    /** Contract 3.4: signature and expiry, then the run row; the scope is taken from the token only. */
    private BusinessScope scope(String token) {
        RunTokenClaims claims = tokens.verify(token);
        runs.requireActiveFailingDeadline(claims);
        return new BusinessScope(claims.merchantId(), claims.surveyId(), claims.ticketId(), claims.runId(),
                claims.revisionIds(), runs.actor(claims));
    }
}
