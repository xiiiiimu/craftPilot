package com.craftpilot.runtime.business;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.decision.MerchantDecisionService;
import com.craftpilot.evidence.EvidenceDtos.EvidenceVerifyRequest;
import com.craftpilot.evidence.EvidenceService;
import com.craftpilot.groupchat.GroupDtos.MessageCard;
import com.craftpilot.groupchat.GroupDtos.PostMessageRequest;
import com.craftpilot.groupchat.GroupService;
import com.craftpilot.memory.MemoryService;
import com.craftpilot.retrieval.RetrievalService;
import com.craftpilot.vision.VisionService;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * In-process {@link BusinessPort} (U3-1). Every query is bounded by the scope's merchant, and revision arguments must
 * be in the scope's authorized list.
 *
 * <p>No method here is {@code @Transactional}: callers own the transaction, and an expected failure (for example
 * FOLLOWUP_INVALID turned into a tool result) must not mark the caller's transaction rollback-only. The delegated
 * write services keep their own {@code @Transactional}.
 */
@Service
public class InProcessBusinessPort implements BusinessPort {
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final EvidenceService evidence;
    private final RetrievalService retrieval;
    private final MemoryService memory;
    private final MerchantDecisionService decisions;
    private final GroupService groups;
    private final VisionService vision;
    private final int followupWaitMinutes;

    public InProcessBusinessPort(JdbcClient jdbc, ObjectMapper mapper, EvidenceService evidence,
                                 RetrievalService retrieval, MemoryService memory, MerchantDecisionService decisions,
                                 @Lazy GroupService groups, VisionService vision,
                                 @Value("${craftpilot.runtime.followup-wait-minutes:30}") int followupWaitMinutes) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.evidence = evidence;
        this.retrieval = retrieval;
        this.memory = memory;
        this.decisions = decisions;
        this.groups = groups;
        this.vision = vision;
        this.followupWaitMinutes = Math.max(1, followupWaitMinutes);
    }

    // ------------------------------------------------------------------ read tools

    @Override
    public Map<String, Object> getSampleSnapshot(BusinessScope scope, UUID revisionId) {
        requireRevision(scope, revisionId);
        UUID merchant = scope.merchantId();
        var rev = jdbc.sql("""
                SELECT r.id, r.revision_no, r.notes, s.name AS style_name
                FROM sample_revision r
                JOIN candidate_style s ON s.merchant_id = r.merchant_id AND s.id = r.style_id
                WHERE r.merchant_id = :m AND r.id = :id
                """).param("m", merchant).param("id", revisionId)
                .query((rs, i) -> Map.<String, Object>of(
                        "revisionId", rs.getObject("id", UUID.class),
                        "revisionNo", rs.getInt("revision_no"),
                        "styleName", rs.getString("style_name"),
                        "notes", rs.getString("notes") == null ? "" : rs.getString("notes")))
                .optional().orElseThrow(ApiFailure::notFound);
        List<Map<String, Object>> bom = jdbc.sql("""
                SELECT line_no, material_code, material_name, quantity, unit
                FROM bom_item WHERE merchant_id = :m AND revision_id = :r ORDER BY line_no
                """).param("m", merchant).param("r", revisionId)
                .query((rs, i) -> Map.<String, Object>of(
                        "lineNo", rs.getInt("line_no"),
                        "materialCode", rs.getString("material_code"),
                        "materialName", rs.getString("material_name"),
                        "quantity", rs.getBigDecimal("quantity"),
                        "unit", rs.getString("unit"))).list();
        Map<String, Object> out = new LinkedHashMap<>(rev);
        out.put("bom", bom);
        out.put("surveyId", scope.surveyId());
        return out;
    }

    @Override
    public Map<String, Object> getSurveyStats(BusinessScope scope, UUID revisionId, String statsVersion) {
        requireRevision(scope, revisionId);
        UUID merchant = scope.merchantId();
        UUID surveyId = scope.surveyId();
        long issues = jdbc.sql("""
                SELECT COUNT(*) FROM feedback_issue
                WHERE merchant_id = :m AND survey_id = :survey AND revision_id = :r AND status = 'OPEN'
                """).param("m", merchant).param("survey", surveyId).param("r", revisionId)
                .query(Long.class).single();
        long active = jdbc.sql("""
                SELECT COUNT(*) FROM evidence_ref
                WHERE merchant_id = :m AND survey_id = :survey AND revision_id = :r AND visibility = 'ACTIVE'
                """).param("m", merchant).param("survey", surveyId).param("r", revisionId)
                .query(Long.class).single();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("revisionId", revisionId);
        out.put("openIssues", issues);
        out.put("activeEvidence", active);
        if (!"1".equals(statsVersion)) {
            out.put("polls", pollResults(merchant, surveyId, revisionId));
        }
        return out;
    }

    /** v2: vote counts per option for every poll on this revision (aggregates, not citable evidence). */
    private List<Map<String, Object>> pollResults(UUID merchant, UUID surveyId, UUID revisionId) {
        record Row(UUID pollId, String kind, String question, String label, long votes) {}
        List<Row> rows = jdbc.sql("""
                SELECT p.id AS poll_id, p.kind, p.question, o.label, COUNT(v.member_id) AS votes
                FROM survey_poll p
                JOIN survey_poll_option o ON o.merchant_id = p.merchant_id AND o.poll_id = p.id
                LEFT JOIN survey_vote v ON v.merchant_id = o.merchant_id AND v.survey_id = p.survey_id
                                       AND v.poll_id = o.poll_id AND v.option_id = o.id
                WHERE p.merchant_id = :m AND p.survey_id = :survey AND p.revision_id = :r
                GROUP BY p.id, p.kind, p.question, p.created_at, o.id, o.label, o.position
                ORDER BY p.created_at, p.id, o.position
                """).param("m", merchant).param("survey", surveyId).param("r", revisionId)
                .query((rs, i) -> new Row(rs.getObject("poll_id", UUID.class), rs.getString("kind"),
                        rs.getString("question"), rs.getString("label"), rs.getLong("votes")))
                .list();
        Map<UUID, Map<String, Object>> polls = new LinkedHashMap<>();
        for (Row row : rows) {
            Map<String, Object> poll = polls.computeIfAbsent(row.pollId(), id -> {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("pollId", id);
                p.put("kind", row.kind());
                p.put("question", row.question());
                p.put("totalVotes", 0L);
                p.put("options", new ArrayList<Map<String, Object>>());
                return p;
            });
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> options = (List<Map<String, Object>>) poll.get("options");
            options.add(Map.of("label", row.label(), "votes", row.votes()));
            poll.put("totalVotes", (Long) poll.get("totalVotes") + row.votes());
        }
        return new ArrayList<>(polls.values());
    }

    @Override
    public Map<String, Object> searchEvidence(BusinessScope scope, UUID revisionId, String query, int topK) {
        requireRevision(scope, revisionId);
        var result = retrieval.search(scope.actor(), scope.merchantId(), scope.surveyId(), revisionId, query, topK);
        List<Map<String, Object>> hits = result.hits().stream()
                .map(h -> Map.<String, Object>of(
                        "evidenceId", h.evidenceId(),
                        "chunkId", h.chunkId(),
                        "score", h.score(),
                        "summary", h.summary() == null ? "" : h.summary()))
                .toList();
        return Map.of("retrievalMode", result.retrievalMode(), "hits", hits);
    }

    @Override
    public EvidenceCheck verifyEvidenceBatch(BusinessScope scope, List<UUID> evidenceIds) {
        var verified = evidence.verifyForTicket(scope.actor(), scope.merchantId(), scope.surveyId(),
                scope.ticketId(), new EvidenceVerifyRequest(evidenceIds));
        return new EvidenceCheck(verified.validIds(), verified.invalidIds());
    }

    @Override
    public Map<String, Object> getVisionComparison(BusinessScope scope, UUID comparisonId) {
        Map<String, Object> row = jdbc.sql("""
                SELECT id, status, left_revision_id, right_revision_id, evidence_id, gap_code,
                       visible_differences::text AS diffs
                FROM vision_comparison
                WHERE merchant_id = :m AND id = :id AND (survey_id IS NULL OR survey_id = :survey)
                """).param("m", scope.merchantId()).param("id", comparisonId).param("survey", scope.surveyId())
                .query((rs, i) -> visionRow(rs)).optional().orElseThrow(ApiFailure::notFound);
        return attachVisionEvidence(scope, row);
    }

    @Override
    public Optional<Map<String, Object>> findVisionComparison(BusinessScope scope, UUID leftRevisionId,
                                                               UUID rightRevisionId) {
        if (leftRevisionId == null || rightRevisionId == null) {
            return Optional.empty();
        }
        return jdbc.sql("""
                SELECT id, status, left_revision_id, right_revision_id, evidence_id, gap_code,
                       visible_differences::text AS diffs
                FROM vision_comparison
                WHERE merchant_id = :m AND survey_id = :survey
                  AND ((left_revision_id = :left AND right_revision_id = :right)
                    OR (left_revision_id = :right AND right_revision_id = :left))
                ORDER BY created_at DESC
                LIMIT 1
                """).param("m", scope.merchantId()).param("survey", scope.surveyId())
                .param("left", leftRevisionId).param("right", rightRevisionId)
                .query((rs, i) -> visionRow(rs)).optional().map(row -> attachVisionEvidence(scope, row));
    }

    private static Map<String, Object> visionRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("comparisonId", rs.getObject("id", UUID.class));
        m.put("status", rs.getString("status"));
        m.put("leftRevisionId", rs.getObject("left_revision_id", UUID.class));
        m.put("rightRevisionId", rs.getObject("right_revision_id", UUID.class));
        m.put("evidenceId", rs.getObject("evidence_id", UUID.class));
        m.put("gapCode", rs.getString("gap_code"));
        m.put("visibleDifferences", rs.getString("diffs"));
        return m;
    }

    /** Grade-B evidence_ref for SUCCEEDED comparisons that were seeded/stored without one. */
    private Map<String, Object> attachVisionEvidence(BusinessScope scope, Map<String, Object> row) {
        if (row.get("evidenceId") != null || !"SUCCEEDED".equals(String.valueOf(row.get("status")))) {
            return row;
        }
        UUID comparisonId = (UUID) row.get("comparisonId");
        UUID evidenceId = vision.ensureEvidence(scope.merchantId(), scope.surveyId(), comparisonId);
        if (evidenceId != null) {
            row.put("evidenceId", evidenceId);
        }
        return row;
    }

    @Override
    public List<MemoryItem> listActiveMemory(UUID merchant) {
        return memory.listActive(merchant).stream()
                .map(e -> new MemoryItem(e.id(), e.summary(), e.scopeType(), e.scopeKey(), e.publishedAt()))
                .toList();
    }

    @Override
    public Optional<ResearchWindow> getSurveyResearchWindow(UUID merchant, UUID surveyId) {
        return jdbc.sql("""
                SELECT status, starts_at, intake_until, closing_deadline_at,
                       GREATEST(0, COALESCE((EXTRACT(EPOCH FROM (intake_until - clock_timestamp())) * 1000)::bigint, 0))
                           AS remaining_ms,
                       COALESCE(status = 'ACTIVE' AND starts_at <= clock_timestamp()
                                AND clock_timestamp() < intake_until
                                AND intake_until - clock_timestamp() >= make_interval(mins => :wait), false)
                           AS accepts_followup,
                       COALESCE(status = 'ACTIVE' AND clock_timestamp() < intake_until, false) AS intake_open
                FROM survey_session WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", surveyId).param("wait", followupWaitMinutes)
                .query((rs, i) -> new ResearchWindow(
                        rs.getString("status"),
                        rs.getObject("starts_at", OffsetDateTime.class),
                        rs.getObject("intake_until", OffsetDateTime.class),
                        rs.getObject("closing_deadline_at", OffsetDateTime.class),
                        rs.getLong("remaining_ms"),
                        rs.getBoolean("accepts_followup"),
                        rs.getBoolean("intake_open")))
                .optional();
    }

    @Override
    public List<UUID> listEvidenceSince(UUID merchant, UUID surveyId, OffsetDateTime since) {
        if (since == null) {
            return List.of();
        }
        return jdbc.sql("""
                SELECT e.id
                FROM evidence_ref e
                JOIN feedback_opinion o ON o.merchant_id = e.merchant_id AND o.id = e.source_id
                JOIN group_message m ON m.merchant_id = o.merchant_id AND m.id = o.message_id
                WHERE e.merchant_id = :m AND e.survey_id = :survey AND e.visibility = 'ACTIVE'
                  AND e.source_type = 'FEEDBACK_OPINION'
                  AND m.received_at > :published
                ORDER BY e.seq
                """).param("m", merchant).param("survey", surveyId).param("published", since)
                .query(UUID.class).list();
    }

    @Override
    public ResearchCounts researchContextCounts(UUID merchant, UUID surveyId) {
        long active = jdbc.sql("""
                SELECT COUNT(*) FROM evidence_ref
                WHERE merchant_id = :m AND survey_id = :survey AND visibility = 'ACTIVE'
                """).param("m", merchant).param("survey", surveyId).query(Long.class).single();
        long issues = jdbc.sql("""
                SELECT COUNT(*) FROM feedback_issue
                WHERE merchant_id = :m AND survey_id = :survey AND status = 'OPEN'
                """).param("m", merchant).param("survey", surveyId).query(Long.class).single();
        return new ResearchCounts(active, issues);
    }

    @Override
    public ResearchScope freezeResearchScope(BusinessScope scope) {
        UUID merchant = scope.merchantId();
        UUID surveyId = scope.surveyId();
        for (UUID revisionId : scope.revisionIds()) {
            boolean exists = jdbc.sql("""
                    SELECT 1 FROM sample_revision WHERE merchant_id = :m AND id = :id
                    """).param("m", merchant).param("id", revisionId).query(Integer.class).optional().isPresent();
            if (!exists) {
                throw ApiFailure.notFound();
            }
        }
        var before = jdbc.sql("""
                SELECT evidence_watermark, status, evidence_seq FROM survey_session
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", surveyId)
                .query((rs, i) -> new Object[] {
                        rs.getObject("evidence_watermark"),
                        rs.getString("status"),
                        rs.getObject("evidence_seq")
                })
                .optional().orElseThrow(ApiFailure::notFound);
        boolean created = before[0] == null;
        if (created) {
            jdbc.sql("""
                    UPDATE survey_session
                    SET evidence_watermark = COALESCE(evidence_watermark, evidence_seq),
                        updated_at = clock_timestamp()
                    WHERE merchant_id = :m AND id = :id AND evidence_watermark IS NULL
                    """).param("m", merchant).param("id", surveyId).update();
        }
        var after = jdbc.sql("""
                SELECT evidence_watermark, status FROM survey_session
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", surveyId)
                .query((rs, i) -> new Object[] {
                        rs.getObject("evidence_watermark") == null ? 0L : rs.getLong("evidence_watermark"),
                        rs.getString("status")
                })
                .single();
        long watermark = ((Number) after[0]).longValue();
        return new ResearchScope(watermark, List.copyOf(scope.revisionIds()), String.valueOf(after[1]), created);
    }

    @Override
    public Map<UUID, UUID> concernAuthors(UUID merchant, UUID surveyId, List<UUID> evidenceIds) {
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

    // ------------------------------------------------------------------ write-backs

    @Override
    public ReportResult publishResearchReport(BusinessScope scope, Map<String, Object> content,
                                              List<UUID> evidenceIds) {
        var published = decisions.publishReportResult(scope.merchantId(), scope.surveyId(), scope.runId(), content,
                evidenceIds);
        return new ReportResult(published.id(), published.created());
    }

    @Override
    public DecisionResult requestMerchantDecision(BusinessScope scope, UUID reportId, UUID revisionId,
                                                  String recommendation) {
        requireRevision(scope, revisionId);
        var requested = decisions.requestDecisionResult(scope.actor(), scope.merchantId(), scope.surveyId(),
                scope.runId(), reportId, revisionId, recommendation);
        var view = requested.view();
        return new DecisionResult(view.id(), view.status(), view.recommendation(), view.reportHash(), view.version(),
                requested.created());
    }

    @Override
    public ProposalResult proposeMemory(BusinessScope scope, String scopeType, String scopeKey, String summary,
                                        List<UUID> evidenceIds, String idempotencyKey) {
        var proposed = memory.propose(scope.actor(), scope.merchantId(), scope.surveyId(), scope.runId(), scopeType,
                scopeKey, summary, evidenceIds, idempotencyKey);
        return new ProposalResult(proposed.proposal().id(), proposed.proposal().status(), proposed.created());
    }

    @Override
    public FollowupSubmission submitFollowup(BusinessScope scope, String question, List<String> options,
                                             UUID revisionId, String operationKey) {
        UUID merchant = scope.merchantId();
        boolean accepts = getSurveyResearchWindow(merchant, scope.surveyId())
                .map(ResearchWindow::acceptsFollowup).orElse(false);
        if (!accepts) {
            throw ApiFailure.conflict("SURVEY_WINDOW_CLOSED", "Survey does not accept a follow-up now");
        }
        String text = question == null ? "" : question.trim();
        if (text.isEmpty() || text.length() > 240) {
            throw followupInvalid();
        }
        if (options != null) {
            List<String> seen = new ArrayList<>();
            for (String option : options) {
                String label = option == null ? "" : option.trim();
                if (label.isEmpty() || label.length() > 160 || seen.contains(label)) {
                    throw followupInvalid();
                }
                seen.add(label);
            }
            if (seen.size() < 2 || seen.size() > 6) {
                throw followupInvalid();
            }
            options = seen;
        }
        UUID revision = revisionId != null ? revisionId
                : scope.revisionIds().isEmpty() ? null : scope.revisionIds().getFirst();
        if (revision == null || !scope.revisionIds().contains(revision)) {
            throw followupInvalid();
        }
        String optionsJson = options == null || options.isEmpty() ? null : write(options);

        var existing = jdbc.sql("""
                SELECT id, status, question, options_json::text AS options, revision_id, run_id
                FROM followup_request
                WHERE merchant_id = :m AND operation_key = :key
                """).param("m", merchant).param("key", operationKey)
                .query((rs, i) -> {
                    Map<String, Object> m = new HashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("status", rs.getString("status"));
                    m.put("question", rs.getString("question"));
                    m.put("options", rs.getString("options"));
                    m.put("revisionId", rs.getObject("revision_id", UUID.class));
                    m.put("runId", rs.getObject("run_id", UUID.class));
                    return m;
                })
                .optional().orElse(null);
        if (existing != null) {
            boolean same = text.equals(existing.get("question")) && revision.equals(existing.get("revisionId"))
                    && scope.runId().equals(existing.get("runId"))
                    && Objects.equals(options, readOptions((String) existing.get("options")).orElse(null));
            if (!same) {
                throw ApiFailure.idempotencyConflict();
            }
            return new FollowupSubmission((UUID) existing.get("id"), (String) existing.get("status"), false);
        }
        UUID followupId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO followup_request
                (merchant_id, id, survey_id, run_id, question, options_json, revision_id, status, operation_key,
                 deadline_remaining_ms, paused_at)
                VALUES (:m, :id, :survey, :run, :question, CAST(:options AS jsonb), :rev, 'PENDING_APPROVAL', :key,
                        0, clock_timestamp())
                """).param("m", merchant).param("id", followupId).param("survey", scope.surveyId())
                .param("run", scope.runId()).param("question", text).param("options", optionsJson)
                .param("rev", revision).param("key", operationKey).update();
        return new FollowupSubmission(followupId, "PENDING_APPROVAL", true);
    }

    @Override
    public PublishedFollowup publishFollowup(UUID merchant, UUID followupId, UUID publisherPrincipalId) {
        record Row(UUID surveyId, String status, String question, String options, UUID revisionId, UUID pollId,
                   UUID messageId, String approvalStatus, UUID approver) {}
        Row row = jdbc.sql("""
                SELECT f.survey_id, f.status, f.question, f.options_json::text AS options, f.revision_id,
                       f.poll_id, f.message_id, a.status AS approval_status, a.decision_actor
                FROM followup_request f
                LEFT JOIN approval a ON a.merchant_id = f.merchant_id AND a.id = f.approval_id
                WHERE f.merchant_id = :m AND f.id = :id
                """).param("m", merchant).param("id", followupId)
                .query((rs, i) -> new Row(rs.getObject("survey_id", UUID.class), rs.getString("status"),
                        rs.getString("question"), rs.getString("options"), rs.getObject("revision_id", UUID.class),
                        rs.getObject("poll_id", UUID.class), rs.getObject("message_id", UUID.class),
                        rs.getString("approval_status"), rs.getObject("decision_actor", UUID.class)))
                .optional().orElseThrow(ApiFailure::notFound);
        if (row.pollId() != null || row.messageId() != null) {
            return new PublishedFollowup(followupId, row.messageId(), row.pollId());
        }
        if (!"PENDING_APPROVAL".equals(row.status())
                || !List.of("APPROVED", "CONSUMED").contains(String.valueOf(row.approvalStatus()))) {
            throw ApiFailure.conflict("FOLLOWUP_NOT_AVAILABLE", "Follow-up is not approved for publishing");
        }
        if (row.approver() == null
                || publisherPrincipalId != null && !publisherPrincipalId.equals(row.approver())) {
            throw ApiFailure.forbidden();
        }
        boolean open = getSurveyResearchWindow(merchant, row.surveyId()).map(ResearchWindow::intakeOpen)
                .orElse(false);
        if (!open) {
            throw ApiFailure.conflict("SURVEY_WINDOW_CLOSED", "Survey intake is closed");
        }
        Optional<List<String>> options = readOptions(row.options());
        if (options.isPresent()) {
            UUID pollId = UUID.randomUUID();
            jdbc.sql("""
                    INSERT INTO survey_poll (merchant_id, survey_id, id, revision_id, kind, question)
                    VALUES (:m, :survey, :id, :rev, 'FOLLOWUP', :question)
                    """).param("m", merchant).param("survey", row.surveyId()).param("id", pollId)
                    .param("rev", row.revisionId()).param("question", row.question()).update();
            int pos = 0;
            for (String label : options.get()) {
                jdbc.sql("""
                        INSERT INTO survey_poll_option (merchant_id, poll_id, id, label, position)
                        VALUES (:m, :poll, :id, :label, :pos)
                        """).param("m", merchant).param("poll", pollId).param("id", UUID.randomUUID())
                        .param("label", label).param("pos", pos++).update();
            }
            jdbc.sql("""
                    UPDATE followup_request SET poll_id = :poll
                    WHERE merchant_id = :m AND id = :id
                    """).param("m", merchant).param("id", followupId).param("poll", pollId).update();
            return new PublishedFollowup(followupId, null, pollId);
        }
        UUID groupId = jdbc.sql("SELECT group_id FROM survey_session WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", row.surveyId()).query(UUID.class).single();
        UUID clientMsgId = UUID.nameUUIDFromBytes(("followup-message:" + followupId).getBytes(StandardCharsets.UTF_8));
        var saved = groups.postMessage(row.approver(), merchant, groupId, new PostMessageRequest(
                clientMsgId, row.question(), List.of(), null, new MessageCard(row.revisionId())));
        jdbc.sql("""
                UPDATE followup_request SET message_id = :message
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", followupId).param("message", saved.id()).update();
        return new PublishedFollowup(followupId, saved.id(), null);
    }

    @Override
    public FeedbackCount countFollowupFeedback(UUID merchant, UUID surveyId, OffsetDateTime publishedAt,
                                               UUID excludeMessageId) {
        if (publishedAt == null) {
            return new FeedbackCount(0, 0);
        }
        long messages;
        if (excludeMessageId == null) {
            messages = jdbc.sql("""
                    SELECT COUNT(*) FROM group_message
                    WHERE merchant_id = :m AND survey_id = :survey AND received_at > :published
                    """).param("m", merchant).param("survey", surveyId).param("published", publishedAt)
                    .query(Long.class).single();
        } else {
            messages = jdbc.sql("""
                    SELECT COUNT(*) FROM group_message
                    WHERE merchant_id = :m AND survey_id = :survey AND received_at > :published
                      AND id <> :message
                    """).param("m", merchant).param("survey", surveyId).param("published", publishedAt)
                    .param("message", excludeMessageId).query(Long.class).single();
        }
        long votes = jdbc.sql("""
                SELECT COUNT(*) FROM survey_vote
                WHERE merchant_id = :m AND survey_id = :survey AND created_at > :published
                """).param("m", merchant).param("survey", surveyId).param("published", publishedAt)
                .query(Long.class).single();
        return new FeedbackCount(messages, votes);
    }

    @Override
    public FeedbackCount countFollowupFeedback(UUID merchant, UUID followupId) {
        var row = jdbc.sql("""
                SELECT survey_id, published_at, message_id FROM followup_request
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", followupId)
                .query((rs, i) -> new Object[] {
                        rs.getObject("survey_id", UUID.class),
                        rs.getObject("published_at", OffsetDateTime.class),
                        rs.getObject("message_id", UUID.class)
                }).optional().orElse(null);
        if (row == null) {
            return new FeedbackCount(0, 0);
        }
        return countFollowupFeedback(merchant, (UUID) row[0], (OffsetDateTime) row[1], (UUID) row[2]);
    }

    // ------------------------------------------------------------------ helpers

    private static void requireRevision(BusinessScope scope, UUID revisionId) {
        if (revisionId == null || !scope.revisionIds().contains(revisionId)) {
            throw ApiFailure.forbidden();
        }
    }

    private static ApiFailure followupInvalid() {
        return ApiFailure.unprocessable("FOLLOWUP_INVALID", "Invalid follow-up");
    }

    /** Empty for a plain-message follow-up (no options stored). */
    private Optional<List<String>> readOptions(String json) {
        if (json == null || json.isBlank() || "null".equals(json)) {
            return Optional.empty();
        }
        try {
            List<String> options = new ArrayList<>();
            for (JsonNode node : mapper.readTree(json)) {
                options.add(node.asText());
            }
            return Optional.of(options);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String write(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
