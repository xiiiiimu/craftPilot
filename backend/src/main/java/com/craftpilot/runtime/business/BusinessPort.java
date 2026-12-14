package com.craftpilot.runtime.business;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Agent platform to business (contract section 5): the only way code under {@code runtime/} (outside this package)
 * reads or writes business data. {@link InProcessBusinessPort} is the in-process adapter and may call business
 * services such as {@code com.craftpilot.decision.MerchantDecisionService}; {@code InternalBusinessController}
 * exposes the same methods on the management port for U4.
 *
 * <p>Read tools return the JSON-shaped maps the tools have always returned, so tool results and their hashes do not
 * change. Failures are {@link com.craftpilot.common.ApiFailure}s with the codes of contract section 4.
 */
public interface BusinessPort {

    record EvidenceCheck(List<UUID> validIds, List<UUID> invalidIds) {}

    record MemoryItem(
            UUID id,
            String summary,
            String scopeType,
            String scopeKey,
            OffsetDateTime publishedAt
    ) {
        public MemoryItem(UUID id, String summary) {
            this(id, summary, null, null, null);
        }
    }

    /**
     * {@code intakeOpen}: ACTIVE and before {@code intakeUntil}. {@code acceptsFollowup}: also started, and at least
     * the configured follow-up wait is left before {@code intakeUntil}.
     */
    record ResearchWindow(String status, OffsetDateTime startsAt, OffsetDateTime intakeUntil,
                          OffsetDateTime closingDeadlineAt, long remainingIntakeMs, boolean acceptsFollowup,
                          boolean intakeOpen) {}

    record ResearchCounts(long activeEvidence, long openIssues) {}

    record ReportResult(UUID reportId, boolean created) {}

    record DecisionResult(UUID decisionId, String status, String recommendation, String reportHash, long version,
                          boolean created) {}

    record ProposalResult(UUID proposalId, String status, boolean created) {}

    record FollowupSubmission(UUID followupId, String status, boolean created) {}

    record PublishedFollowup(UUID followupId, UUID messageId, UUID pollId) {}

    record FeedbackCount(long messageCount, long voteCount) {
        public long total() {
            return messageCount + voteCount;
        }
    }

    /**
     * U5 snapshot: CAS-set {@code evidence_watermark} when still null, otherwise return the frozen value, plus
     * authorized revisions and survey status. Idempotent per survey.
     */
    record ResearchScope(long evidenceWatermark, List<UUID> revisionIds, String surveyStatus, boolean created) {}

    // ------------------------------------------------------------------ read tools (contract 5.1)

    /** {@code sample_get_snapshot}; FORBIDDEN unless {@code revisionId} is in the scope. */
    Map<String, Object> getSampleSnapshot(BusinessScope scope, UUID revisionId);

    /** {@code survey_get_stats}; {@code statsVersion} "1" leaves out the poll results. */
    Map<String, Object> getSurveyStats(BusinessScope scope, UUID revisionId, String statsVersion);

    /** {@code evidence_search}. */
    Map<String, Object> searchEvidence(BusinessScope scope, UUID revisionId, String query, int topK);

    /** Ticket-scope evidence check shared by the final-answer validator and {@code evidence_verify}. */
    EvidenceCheck verifyEvidenceBatch(BusinessScope scope, List<UUID> evidenceIds);

    /** {@code vision_get_comparison}. */
    Map<String, Object> getVisionComparison(BusinessScope scope, UUID comparisonId);

    /**
     * Latest vision comparison for the survey whose left/right revisions match {@code left}/{@code right}
     * in either order. Empty when none exists.
     */
    java.util.Optional<Map<String, Object>> findVisionComparison(BusinessScope scope, UUID leftRevisionId,
                                                                  UUID rightRevisionId);

    /** Active memories of the merchant (background only, never citable evidence). */
    List<MemoryItem> listActiveMemory(UUID merchant);

    /** Empty when the survey does not exist for this merchant (NOT_FOUND over HTTP). */
    Optional<ResearchWindow> getSurveyResearchWindow(UUID merchant, UUID surveyId);

    /** Opinion evidence of the survey from messages received after {@code since}, in {@code seq} order. */
    List<UUID> listEvidenceSince(UUID merchant, UUID surveyId, OffsetDateTime since);

    /** Active evidence and open issues of a survey, for the task card. */
    ResearchCounts researchContextCounts(UUID merchant, UUID surveyId);

    /**
     * Freezes the research evidence watermark for the token's survey (CAS when unset) and returns the authorized
     * revision list from the run scope. Invalid sample revisions fail with NOT_FOUND.
     */
    ResearchScope freezeResearchScope(BusinessScope scope);

    /** Author of each cited active opinion evidence of the survey (other evidence has no author and is left out). */
    Map<UUID, UUID> concernAuthors(UUID merchant, UUID surveyId, List<UUID> evidenceIds);

    // ------------------------------------------------------------------ write-backs (contract 5.2)

    /** At most one report per {@code (merchant, run)}; a retry returns the existing report. */
    ReportResult publishResearchReport(BusinessScope scope, Map<String, Object> content, List<UUID> evidenceIds);

    /** Idempotent on {@code (merchant, report, revision)}; FORBIDDEN unless {@code revisionId} is in the scope. */
    DecisionResult requestMerchantDecision(BusinessScope scope, UUID reportId, UUID revisionId,
                                           String recommendation);

    /**
     * Memory proposal without a decision (contract 11.4). Without {@code idempotencyKey} every call creates a new
     * proposal, as before; with one, a retry returns the same proposal.
     */
    ProposalResult proposeMemory(BusinessScope scope, String scopeType, String scopeKey, String summary,
                                 List<UUID> evidenceIds, String idempotencyKey);

    /**
     * Validates and records a follow-up ({@code followup_request}, PENDING_APPROVAL), idempotent on
     * {@code operationKey}. Does not touch the run or create the approval: that stays with the agent platform.
     * {@code options} is null for a plain message; {@code revisionId} null means the first authorized revision.
     */
    FollowupSubmission submitFollowup(BusinessScope scope, String question, List<String> options, UUID revisionId,
                                      String operationKey);

    /**
     * Posts an approved follow-up to the group (message or FOLLOWUP poll) and records the message / poll id.
     * Authorized by the approved follow-up itself, no run scope (contract 11.1). {@code publisherPrincipalId} null
     * means the approver.
     */
    PublishedFollowup publishFollowup(UUID merchant, UUID followupId, UUID publisherPrincipalId);

    /** Messages (other than the follow-up's own) and votes of the survey after {@code publishedAt}. */
    FeedbackCount countFollowupFeedback(UUID merchant, UUID surveyId, OffsetDateTime publishedAt,
                                        UUID excludeMessageId);

    /** {@link #countFollowupFeedback(UUID, UUID, OffsetDateTime, UUID)} for a recorded follow-up; zero before it is published. */
    FeedbackCount countFollowupFeedback(UUID merchant, UUID followupId);
}
