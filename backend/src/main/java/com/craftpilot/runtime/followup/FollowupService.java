package com.craftpilot.runtime.followup;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.runtime.business.BusinessPort;
import com.craftpilot.runtime.business.BusinessPort.ResearchWindow;
import com.craftpilot.runtime.business.BusinessScope;
import com.craftpilot.runtime.hitl.ApprovalService;
import com.craftpilot.runtime.ledger.BudgetService;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class FollowupService {
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final ApprovalService approvals;
    private final BusinessPort business;
    private final BudgetService budget;
    private final boolean enabled;
    private final int feedbackThreshold;
    private final int waitMinutes;

    public FollowupService(JdbcClient jdbc, ObjectMapper mapper, @Lazy ApprovalService approvals,
                           @Lazy BusinessPort business, BudgetService budget,
                           @Value("${craftpilot.runtime.followup-enabled:false}") boolean enabled,
                           @Value("${craftpilot.runtime.followup-feedback-threshold:1}") int feedbackThreshold,
                           @Value("${craftpilot.runtime.followup-wait-minutes:30}") int waitMinutes) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.approvals = approvals;
        this.business = business;
        this.budget = budget;
        this.enabled = enabled;
        this.feedbackThreshold = Math.max(1, feedbackThreshold);
        this.waitMinutes = Math.max(1, waitMinutes);
    }

    public boolean enabled() {
        return enabled;
    }

    public int feedbackThreshold() {
        return feedbackThreshold;
    }

    public boolean offer(UUID merchant, UUID surveyId, UUID runId, String promptVersion) {
        if (!enabled || !"5".equals(promptVersion) || alreadyAsked(merchant, runId)) {
            return false;
        }
        return business.getSurveyResearchWindow(merchant, surveyId).map(ResearchWindow::acceptsFollowup)
                .orElse(false);
    }

    public boolean alreadyAsked(UUID merchant, UUID runId) {
        return jdbc.sql("""
                SELECT 1 FROM followup_request
                WHERE merchant_id = :m AND run_id = :run
                LIMIT 1
                """).param("m", merchant).param("run", runId).query(Integer.class).optional().isPresent();
    }

    @Transactional
    public Map<String, Object> request(UUID actor, UUID merchant, UUID surveyId, UUID runId, UUID taskId,
                                       UUID turnId, int ordinal, JsonNode args, String promptVersion) {
        if (!offer(merchant, surveyId, runId, promptVersion)) {
            return Map.of("ok", false, "error", "FOLLOWUP_NOT_AVAILABLE", "tool", "request_followup");
        }
        String question = args.path("question").asText("");
        List<String> options = null;
        if (args.has("options") && !args.get("options").isNull()) {
            if (!args.get("options").isArray()) {
                return Map.of("ok", false, "error", "FOLLOWUP_INVALID", "tool", "request_followup");
            }
            options = new ArrayList<>();
            for (JsonNode option : args.get("options")) {
                options.add(option.asText(""));
            }
        }
        UUID requestedRevision = null;
        if (args.hasNonNull("revisionId")) {
            try {
                requestedRevision = UUID.fromString(args.get("revisionId").asText());
            } catch (IllegalArgumentException ex) {
                return Map.of("ok", false, "error", "FOLLOWUP_INVALID", "tool", "request_followup");
            }
        }
        UUID ticketId = jdbc.sql("SELECT ticket_id FROM agent_run WHERE merchant_id = :m AND id = :run")
                .param("m", merchant).param("run", runId).query(UUID.class).single();
        BusinessScope scope = BusinessScope.forRun(jdbc, merchant, surveyId, ticketId, runId, actor);

        String operationKey = "followup:" + runId + ":" + turnId + ":" + ordinal;
        BusinessPort.FollowupSubmission submitted;
        try {
            submitted = business.submitFollowup(scope, question, options, requestedRevision, operationKey);
        } catch (ApiFailure ex) {
            String error = "SURVEY_WINDOW_CLOSED".equals(ex.code()) ? "FOLLOWUP_NOT_AVAILABLE" : "FOLLOWUP_INVALID";
            return Map.of("ok", false, "error", error, "tool", "request_followup");
        }
        UUID followupId = submitted.followupId();
        if (!submitted.created()) {
            Map<String, Object> replay = new LinkedHashMap<>();
            replay.put("ok", true);
            replay.put("followupId", followupId);
            replay.put("approvalId", jdbc.sql("""
                    SELECT approval_id FROM followup_request WHERE merchant_id = :m AND id = :id
                    """).param("m", merchant).param("id", followupId).query(UUID.class).optional().orElse(null));
            replay.put("status", submitted.status());
            replay.put("paused", true);
            return replay;
        }

        releaseHeld(merchant, runId);
        jdbc.sql("""
                UPDATE followup_request SET deadline_remaining_ms = GREATEST(0,
                    (EXTRACT(EPOCH FROM (r.execution_deadline - clock_timestamp())) * 1000)::bigint)
                FROM agent_run r
                WHERE followup_request.merchant_id = :m AND followup_request.id = :id
                  AND r.merchant_id = followup_request.merchant_id AND r.id = followup_request.run_id
                """).param("m", merchant).param("id", followupId).update();

        OffsetDateTime intakeUntil = business.getSurveyResearchWindow(merchant, surveyId)
                .orElseThrow(ApiFailure::notFound).intakeUntil();
        OffsetDateTime expires = OffsetDateTime.now().plusHours(24);
        if (intakeUntil != null && intakeUntil.isBefore(expires)) {
            expires = intakeUntil;
        }
        var recorded = followupById(merchant, followupId);
        String recordedOptions = (String) recorded.get("options");
        Map<String, Object> operation = new LinkedHashMap<>();
        operation.put("followupId", followupId.toString());
        operation.put("question", recorded.get("question"));
        operation.put("options", recordedOptions == null || recordedOptions.isBlank() || "null".equals(recordedOptions)
                ? List.of() : readOptions(recordedOptions));
        operation.put("revisionId", recorded.get("revisionId").toString());
        var approval = approvals.request(actor, merchant, surveyId, runId, taskId, "FOLLOWUP", operation, expires);
        jdbc.sql("""
                UPDATE followup_request SET approval_id = :approval
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", followupId).param("approval", approval.id()).update();
        releaseLease(merchant, runId, "WAITING_APPROVAL");
        checkpointsPause(merchant, surveyId, runId, followupId, approval.id());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("followupId", followupId);
        result.put("approvalId", approval.id());
        result.put("status", "WAITING_APPROVAL");
        result.put("paused", true);
        result.put("message", "Follow-up is waiting for merchant approval.");
        return result;
    }

    private void checkpointsPause(UUID merchant, UUID surveyId, UUID runId, UUID followupId, UUID approvalId) {
        jdbc.sql("""
                INSERT INTO runtime_event (merchant_id, id, survey_id, run_id, seq, event_type, payload_json)
                SELECT :m, :id, :survey, :run, COALESCE(MAX(seq), 0) + 1, 'FOLLOWUP_REQUESTED', CAST(:payload AS jsonb)
                FROM runtime_event WHERE merchant_id = :m AND run_id = :run
                """).param("m", merchant).param("id", UUID.randomUUID()).param("survey", surveyId)
                .param("run", runId)
                .param("payload", write(Map.of("followupId", followupId.toString(), "approvalId", approvalId.toString())))
                .update();
    }

    @Transactional
    public void onApproved(UUID actor, UUID merchant, UUID approvalId) {
        var row = followupByApproval(merchant, approvalId);
        if (row == null || !"PENDING_APPROVAL".equals(row.get("status"))) {
            return;
        }
        UUID followupId = (UUID) row.get("id");
        UUID runId = (UUID) row.get("runId");
        UUID surveyId = (UUID) row.get("surveyId");
        String runStatus = jdbc.sql("SELECT status FROM agent_run WHERE merchant_id = :m AND id = :id FOR UPDATE")
                .param("m", merchant).param("id", runId).query(String.class).single();
        if (List.of("CANCELLED", "CANCEL_REQUESTED", "FAILED", "EXPIRED", "SUCCEEDED").contains(runStatus)) {
            return;
        }
        boolean open = business.getSurveyResearchWindow(merchant, surveyId).map(ResearchWindow::intakeOpen)
                .orElse(false);
        if (!open) {
            jdbc.sql("""
                    UPDATE followup_request SET status = 'CANCELLED'
                    WHERE merchant_id = :m AND id = :id AND status = 'PENDING_APPROVAL'
                    """).param("m", merchant).param("id", followupId).update();
            resume(merchant, followupId, "SURVEY_CLOSED", "WAITING_APPROVAL");
            return;
        }
        try {
            business.publishFollowup(merchant, followupId, actor);
        } catch (RuntimeException ex) {
            jdbc.sql("""
                    UPDATE followup_request SET status = 'PUBLISH_FAILED'
                    WHERE merchant_id = :m AND id = :id AND status = 'PENDING_APPROVAL'
                    """).param("m", merchant).param("id", followupId).update();
            resume(merchant, followupId, "PUBLISH_FAILED", "WAITING_APPROVAL");
            return;
        }
        jdbc.sql("""
                UPDATE followup_request
                SET status = 'WAITING', published_at = clock_timestamp(),
                    wait_until = clock_timestamp() + make_interval(mins => :wait)
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", followupId).param("wait", waitMinutes).update();
        jdbc.sql("""
                UPDATE approval SET status = 'CONSUMED', consumed_at = clock_timestamp(), version = version + 1
                WHERE merchant_id = :m AND id = :id AND status = 'APPROVED'
                """).param("m", merchant).param("id", approvalId).update();
        releaseHeld(merchant, runId);
        releaseLease(merchant, runId, "WAITING_FOLLOWUP");
        onSurveyFeedback(merchant, surveyId);
    }

    @Transactional
    public void onRejected(UUID merchant, UUID approvalId) {
        var row = followupByApproval(merchant, approvalId);
        if (row == null) {
            return;
        }
        jdbc.sql("""
                UPDATE followup_request SET status = 'REJECTED'
                WHERE merchant_id = :m AND id = :id AND status = 'PENDING_APPROVAL'
                """).param("m", merchant).param("id", row.get("id")).update();
        resume(merchant, (UUID) row.get("id"), "APPROVAL_REJECTED", "WAITING_APPROVAL");
    }

    @Transactional
    public void onExpired(UUID merchant, UUID approvalId) {
        var row = followupByApproval(merchant, approvalId);
        if (row == null) {
            return;
        }
        jdbc.sql("""
                UPDATE followup_request SET status = 'EXPIRED'
                WHERE merchant_id = :m AND id = :id AND status = 'PENDING_APPROVAL'
                """).param("m", merchant).param("id", row.get("id")).update();
        resume(merchant, (UUID) row.get("id"), "APPROVAL_EXPIRED", "WAITING_APPROVAL");
    }

    @Transactional
    public void onCancelled(UUID merchant, UUID runId) {
        jdbc.sql("""
                UPDATE followup_request SET status = 'CANCELLED'
                WHERE merchant_id = :m AND run_id = :run AND status IN ('PENDING_APPROVAL', 'WAITING')
                """).param("m", merchant).param("run", runId).update();
        jdbc.sql("""
                UPDATE approval SET status = 'REVOKED', version = version + 1
                WHERE merchant_id = :m AND run_id = :run AND kind = 'FOLLOWUP' AND status = 'PENDING'
                """).param("m", merchant).param("run", runId).update();
    }

    @Transactional
    public void onSurveyFeedback(UUID merchant, UUID surveyId) {
        List<UUID> waiting = jdbc.sql("""
                SELECT id FROM followup_request
                WHERE merchant_id = :m AND survey_id = :survey AND status = 'WAITING'
                """).param("m", merchant).param("survey", surveyId).query(UUID.class).list();
        for (UUID followupId : waiting) {
            if (feedbackCount(merchant, followupId) >= feedbackThreshold) {
                resume(merchant, followupId, "FEEDBACK_THRESHOLD", "WAITING_FOLLOWUP");
            }
        }
    }

    @Transactional
    public void onSurveyClosed(UUID merchant, UUID surveyId) {
        List<Map<String, Object>> rows = jdbc.sql("""
                SELECT id, status FROM followup_request
                WHERE merchant_id = :m AND survey_id = :survey AND status IN ('PENDING_APPROVAL', 'WAITING')
                """).param("m", merchant).param("survey", surveyId)
                .query((rs, i) -> Map.<String, Object>of(
                        "id", rs.getObject("id", UUID.class),
                        "status", rs.getString("status")))
                .list();
        for (Map<String, Object> row : rows) {
            String expected = "WAITING".equals(row.get("status")) ? "WAITING_FOLLOWUP" : "WAITING_APPROVAL";
            if ("PENDING_APPROVAL".equals(row.get("status"))) {
                jdbc.sql("""
                        UPDATE followup_request SET status = 'CANCELLED'
                        WHERE merchant_id = :m AND id = :id AND status = 'PENDING_APPROVAL'
                        """).param("m", merchant).param("id", row.get("id")).update();
            }
            resume(merchant, (UUID) row.get("id"), "SURVEY_CLOSED", expected);
        }
    }

    @Transactional
    public int scanDue() {
        if (!enabled) {
            return 0;
        }
        int resumed = 0;
        List<UUID[]> due = jdbc.sql("""
                SELECT merchant_id, id FROM followup_request
                WHERE status = 'WAITING' AND wait_until <= clock_timestamp()
                FOR UPDATE SKIP LOCKED
                """).query((rs, i) -> new UUID[] {
                        rs.getObject("merchant_id", UUID.class), rs.getObject("id", UUID.class)
                }).list();
        for (UUID[] row : due) {
            if (resume(row[0], row[1], "TIMEOUT", "WAITING_FOLLOWUP")) {
                resumed++;
            }
        }
        List<UUID[]> ready = jdbc.sql("""
                SELECT merchant_id, id FROM followup_request
                WHERE status = 'WAITING'
                FOR UPDATE SKIP LOCKED
                """).query((rs, i) -> new UUID[] {
                        rs.getObject("merchant_id", UUID.class), rs.getObject("id", UUID.class)
                }).list();
        for (UUID[] row : ready) {
            if (feedbackCount(row[0], row[1]) >= feedbackThreshold
                    && resume(row[0], row[1], "FEEDBACK_THRESHOLD", "WAITING_FOLLOWUP")) {
                resumed++;
            }
        }
        List<UUID[]> expired = jdbc.sql("""
                SELECT f.merchant_id, f.id, f.approval_id
                FROM followup_request f
                JOIN approval a ON a.merchant_id = f.merchant_id AND a.id = f.approval_id
                WHERE f.status = 'PENDING_APPROVAL' AND a.status = 'PENDING'
                  AND a.expires_at <= clock_timestamp()
                FOR UPDATE OF f SKIP LOCKED
                """).query((rs, i) -> new UUID[] {
                        rs.getObject("merchant_id", UUID.class),
                        rs.getObject("id", UUID.class),
                        rs.getObject("approval_id", UUID.class)
                }).list();
        for (UUID[] row : expired) {
            jdbc.sql("""
                    UPDATE approval SET status = 'EXPIRED', version = version + 1, decided_at = clock_timestamp(),
                           decision_reason = 'EXPIRED'
                    WHERE merchant_id = :m AND id = :id AND status = 'PENDING'
                    """).param("m", row[0]).param("id", row[2]).update();
            jdbc.sql("""
                    UPDATE followup_request SET status = 'EXPIRED'
                    WHERE merchant_id = :m AND id = :id AND status = 'PENDING_APPROVAL'
                    """).param("m", row[0]).param("id", row[1]).update();
            if (resume(row[0], row[1], "APPROVAL_EXPIRED", "WAITING_APPROVAL")) {
                resumed++;
            }
        }
        List<UUID[]> pending = jdbc.sql("""
                SELECT merchant_id, id, survey_id
                FROM followup_request
                WHERE status IN ('PENDING_APPROVAL', 'WAITING')
                """).query((rs, i) -> new UUID[] {
                        rs.getObject("merchant_id", UUID.class),
                        rs.getObject("id", UUID.class),
                        rs.getObject("survey_id", UUID.class)
                }).list();
        List<UUID[]> closed = new ArrayList<>();
        for (UUID[] row : pending) {
            boolean surveyClosed = business.getSurveyResearchWindow(row[0], row[2])
                    .map(window -> !window.intakeOpen()).orElse(false);
            boolean locked = surveyClosed && jdbc.sql("""
                    SELECT 1 FROM followup_request
                    WHERE merchant_id = :m AND id = :id AND status IN ('PENDING_APPROVAL', 'WAITING')
                    FOR UPDATE SKIP LOCKED
                    """).param("m", row[0]).param("id", row[1]).query(Integer.class).optional().isPresent();
            if (locked) {
                closed.add(row);
            }
        }
        for (UUID[] row : closed) {
            String status = jdbc.sql("SELECT status FROM followup_request WHERE merchant_id = :m AND id = :id")
                    .param("m", row[0]).param("id", row[1]).query(String.class).optional().orElse("");
            String expected = "WAITING".equals(status) ? "WAITING_FOLLOWUP" : "WAITING_APPROVAL";
            if (resume(row[0], row[1], "SURVEY_CLOSED", expected)) {
                resumed++;
            }
        }
        return resumed;
    }

    public String resumeNotice(UUID merchant, UUID runId) {
        var row = jdbc.sql("""
                SELECT id, question, published_at, resume_reason, survey_id, message_id
                FROM followup_request
                WHERE merchant_id = :m AND run_id = :run AND resume_reason IS NOT NULL
                ORDER BY created_at DESC LIMIT 1
                """).param("m", merchant).param("run", runId)
                .query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("question", rs.getString("question"));
                    m.put("published", rs.getObject("published_at", OffsetDateTime.class));
                    m.put("reason", rs.getString("resume_reason"));
                    m.put("surveyId", rs.getObject("survey_id", UUID.class));
                    return m;
                }).optional().orElse(null);
        if (row == null) {
            return null;
        }
        List<UUID> evidenceIds = newEvidenceIds(merchant, (UUID) row.get("surveyId"),
                (OffsetDateTime) row.get("published"));
        StringBuilder text = new StringBuilder();
        text.append("Follow-up resume. Reason: ").append(row.get("reason")).append(". ");
        text.append("Question: ").append(row.get("question")).append(". ");
        if (row.get("published") == null) {
            text.append("The follow-up was not published. ");
        } else {
            text.append("Published at ").append(row.get("published")).append(". ");
        }
        text.append("以下是追问之后的新反馈");
        if (evidenceIds.isEmpty()) {
            text.append("：当前没有新增证据 ID。");
        } else {
            text.append("：");
            for (int i = 0; i < evidenceIds.size(); i++) {
                if (i > 0) {
                    text.append(", ");
                }
                text.append(evidenceIds.get(i));
            }
            text.append("。");
        }
        text.append(" Do not ask again. Give the final answer from the existing evidence and the new feedback.");
        if ("APPROVAL_REJECTED".equals(row.get("reason")) || "APPROVAL_EXPIRED".equals(row.get("reason"))
                || "PUBLISH_FAILED".equals(row.get("reason"))) {
            text.append(" The follow-up was not sent. Answer from the evidence already collected.");
        }
        return text.toString();
    }

    public List<UUID> newEvidenceIds(UUID merchant, UUID surveyId, OffsetDateTime publishedAt) {
        if (publishedAt == null) {
            return List.of();
        }
        return business.listEvidenceSince(merchant, surveyId, publishedAt);
    }

    private boolean resume(UUID merchant, UUID followupId, String reason, String expectedStatus) {
        var row = jdbc.sql("""
                SELECT id, survey_id, run_id, status, deadline_remaining_ms, paused_at
                FROM followup_request WHERE merchant_id = :m AND id = :id FOR UPDATE
                """).param("m", merchant).param("id", followupId)
                .query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("surveyId", rs.getObject("survey_id", UUID.class));
                    m.put("runId", rs.getObject("run_id", UUID.class));
                    m.put("status", rs.getString("status"));
                    m.put("remaining", rs.getLong("deadline_remaining_ms"));
                    m.put("pausedAt", rs.getObject("paused_at", OffsetDateTime.class));
                    return m;
                }).optional().orElse(null);
        if (row == null) {
            return false;
        }
        UUID runId = (UUID) row.get("runId");
        UUID surveyId = (UUID) row.get("surveyId");
        String runStatus = jdbc.sql("""
                SELECT status FROM agent_run WHERE merchant_id = :m AND id = :id FOR UPDATE
                """).param("m", merchant).param("id", runId).query(String.class).single();
        if (!expectedStatus.equals(runStatus)) {
            return false;
        }
        String commandKey = "followup:" + followupId + ":resume";
        var existing = jdbc.sql("""
                SELECT id FROM resume_command
                WHERE merchant_id = :m AND run_id = :run AND command_key = :key
                """).param("m", merchant).param("run", runId).param("key", commandKey)
                .query(UUID.class).optional();
        if (existing.isPresent()) {
            return false;
        }
        jdbc.sql("""
                INSERT INTO resume_command
                (merchant_id, id, survey_id, run_id, command_key, status, intent)
                VALUES (:m, :id, :survey, :run, :key, 'APPLIED', 'FOLLOWUP_RESUME')
                """).param("m", merchant).param("id", UUID.randomUUID()).param("survey", surveyId)
                .param("run", runId).param("key", commandKey).update();

        ResearchWindow window = business.getSurveyResearchWindow(merchant, surveyId)
                .orElseThrow(ApiFailure::notFound);
        String surveyStatus = window.status();
        OffsetDateTime cap = "CLOSING".equals(surveyStatus) || "CLOSED".equals(surveyStatus)
                ? window.closingDeadlineAt() : window.intakeUntil();
        long remaining = ((Number) row.get("remaining")).longValue();
        OffsetDateTime pausedAt = (OffsetDateTime) row.get("pausedAt");
        long pausedMs = pausedAt == null ? 0 : Math.max(0, java.time.Duration.between(pausedAt, OffsetDateTime.now()).toMillis());
        long extensionMs = Math.min(pausedMs, waitMinutes * 60_000L);
        OffsetDateTime deadline = OffsetDateTime.now().plusNanos((remaining + extensionMs) * 1_000_000L);
        if (cap != null && deadline.isAfter(cap)) {
            deadline = cap;
        }
        if (!deadline.isAfter(OffsetDateTime.now()) || "CLOSED".equals(surveyStatus)
                && cap != null && !cap.isAfter(OffsetDateTime.now())) {
            jdbc.sql("""
                    UPDATE agent_run SET status = 'EXPIRED', terminal_reason = 'FOLLOWUP_WINDOW',
                           version = version + 1, updated_at = clock_timestamp()
                    WHERE merchant_id = :m AND id = :id AND status = :expected
                    """).param("m", merchant).param("id", runId).param("expected", expectedStatus).update();
            jdbc.sql("""
                    UPDATE followup_request SET resume_reason = :reason
                    WHERE merchant_id = :m AND id = :id
                    """).param("m", merchant).param("id", followupId).param("reason", reason).update();
            return true;
        }

        UUID ticketId = jdbc.sql("SELECT ticket_id FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", runId).query(UUID.class).single();
        jdbc.sql("""
                UPDATE assignment SET status = 'DONE', finished_at = clock_timestamp()
                WHERE merchant_id = :m AND ticket_id = :ticket AND status IN ('READY', 'CLAIMED')
                """).param("m", merchant).param("ticket", ticketId).update();
        Integer attemptNo = jdbc.sql("""
                SELECT COALESCE(MAX(attempt_no), 0) + 1 FROM agent_run_attempt
                WHERE merchant_id = :m AND ticket_id = :ticket
                """).param("m", merchant).param("ticket", ticketId).query(Integer.class).single();
        UUID assignmentId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO assignment (merchant_id, id, survey_id, ticket_id, status)
                VALUES (:m, :id, :survey, :ticket, 'READY')
                """).param("m", merchant).param("id", assignmentId).param("survey", surveyId)
                .param("ticket", ticketId).update();
        jdbc.sql("""
                INSERT INTO agent_run_attempt
                (merchant_id, id, survey_id, ticket_id, assignment_id, attempt_no, status)
                VALUES (:m, :id, :survey, :ticket, :assignment, :n, 'PENDING')
                """).param("m", merchant).param("id", attemptId).param("survey", surveyId)
                .param("ticket", ticketId).param("assignment", assignmentId).param("n", attemptNo).update();
        jdbc.sql("""
                UPDATE agent_run SET status = 'QUEUED', attempt_id = :attempt, execution_deadline = :deadline,
                       lease_owner = NULL, lease_until = clock_timestamp() - interval '1 second',
                       version = version + 1, updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :id AND status = :expected
                """).param("m", merchant).param("id", runId).param("attempt", attemptId)
                .param("deadline", deadline).param("expected", expectedStatus).update();
        jdbc.sql("""
                UPDATE followup_request
                SET resume_reason = :reason,
                    status = CASE WHEN status = 'WAITING' THEN 'RESUMED' ELSE status END
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", followupId).param("reason", reason).update();
        return true;
    }

    private long feedbackCount(UUID merchant, UUID followupId) {
        return business.countFollowupFeedback(merchant, followupId).total();
    }

    private Map<String, Object> followupById(UUID merchant, UUID followupId) {
        return jdbc.sql("""
                SELECT question, options_json::text AS options, revision_id
                FROM followup_request WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", followupId)
                .query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("question", rs.getString("question"));
                    m.put("options", rs.getString("options"));
                    m.put("revisionId", rs.getObject("revision_id", UUID.class));
                    return m;
                }).single();
    }

    private Map<String, Object> followupByApproval(UUID merchant, UUID approvalId) {
        return jdbc.sql("""
                SELECT id, survey_id, run_id, status, question, options_json::text AS options, revision_id
                FROM followup_request WHERE merchant_id = :m AND approval_id = :approval
                """).param("m", merchant).param("approval", approvalId)
                .query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("surveyId", rs.getObject("survey_id", UUID.class));
                    m.put("runId", rs.getObject("run_id", UUID.class));
                    m.put("status", rs.getString("status"));
                    m.put("question", rs.getString("question"));
                    m.put("options", rs.getString("options"));
                    m.put("revisionId", rs.getObject("revision_id", UUID.class));
                    return m;
                }).optional().orElse(null);
    }

    private void releaseHeld(UUID merchant, UUID runId) {
        List<UUID> held = jdbc.sql("""
                SELECT id FROM budget_reservation
                WHERE merchant_id = :m AND run_id = :run AND status = 'HELD'
                """).param("m", merchant).param("run", runId).query(UUID.class).list();
        for (UUID reservationId : held) {
            budget.release(merchant, reservationId, runId);
        }
    }

    private void releaseLease(UUID merchant, UUID runId, String status) {
        jdbc.sql("""
                UPDATE agent_run SET status = :status, lease_owner = NULL,
                       lease_until = clock_timestamp() - interval '1 second',
                       lease_epoch = lease_epoch + 1, version = version + 1, updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :id
                  AND status IN ('RUNNING', 'RECOVERING', 'WAITING_APPROVAL')
                """).param("m", merchant).param("id", runId).param("status", status).update();
    }

    private List<String> readOptions(String json) {
        try {
            List<String> options = new ArrayList<>();
            for (JsonNode node : mapper.readTree(json)) {
                options.add(node.asText());
            }
            return options;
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
