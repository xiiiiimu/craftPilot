package com.craftpilot.runtime.trigger;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.runtime.ticket.AssignmentService;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class TriggerService {
    private static final Logger LOG = LoggerFactory.getLogger(TriggerService.class);

    public static final String RULE_VERSION = "r3-trigger-1";

    public static final String SURVEY_CLOSING = "SURVEY_CLOSING";

    public static final String REASON_PLATFORM_UNAVAILABLE = "AGENT_PLATFORM_UNAVAILABLE";

    private final JdbcClient jdbc;
    private final AssignmentService assignments;
    private final TransactionTemplate requiresNew;
    private final Duration closingRetryBase;
    private final Duration closingRetryCap;

    public TriggerService(JdbcClient jdbc, AssignmentService assignments, PlatformTransactionManager transactions,
                          @Value("${craftpilot.runtime.closing-trigger-retry-base-ms:5000}") long retryBaseMs,
                          @Value("${craftpilot.runtime.closing-trigger-retry-cap-ms:300000}") long retryCapMs) {
        this.jdbc = jdbc;
        this.assignments = assignments;
        this.requiresNew = new TransactionTemplate(transactions);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.closingRetryBase = Duration.ofMillis(Math.max(1, retryBaseMs));
        this.closingRetryCap = Duration.ofMillis(Math.max(retryBaseMs, retryCapMs));
    }

    @Transactional
    public UUID acceptManual(UUID actor, UUID merchant, UUID surveyId, UUID groupId, List<UUID> revisionIds,
                             String objective, String sourceKey) {
        return accept(merchant, surveyId, "MANUAL", sourceKey, null, revisionIds, objective, actor);
    }

    @Transactional
    public UUID accept(UUID merchant, UUID surveyId, String sourceType, String sourceKey, UUID revisionHint,
                       List<UUID> revisionIds, String objective, UUID actor) {
        var existing = jdbc.sql("""
                SELECT id FROM source_event
                WHERE merchant_id = :m AND survey_id = :survey AND source_type = :type AND source_key = :key
                """).param("m", merchant).param("survey", surveyId).param("type", sourceType)
                .param("key", sourceKey).query(UUID.class).optional();
        if (existing.isPresent()) {
            UUID priorTicket = jdbc.sql("""
                    SELECT ticket_id FROM trigger_evaluation
                    WHERE merchant_id = :m AND source_event_id = :e AND ticket_id IS NOT NULL
                    ORDER BY created_at DESC LIMIT 1
                    """).param("m", merchant).param("e", existing.get()).query(UUID.class).optional().orElse(null);
            if (priorTicket != null) {
                recordEvaluation(merchant, surveyId, existing.get(), "DEDUPED", priorTicket, "SOURCE_DEDUPED");
                return priorTicket;
            }
        }

        boolean subscribed = jdbc.sql("""
                SELECT 1 FROM subscription
                WHERE merchant_id = :m AND survey_id = :survey AND status = 'ACTIVE'
                  AND (valid_until IS NULL OR valid_until > clock_timestamp())
                """).param("m", merchant).param("survey", surveyId).query(Integer.class).optional().isPresent();
        if (!subscribed && !"MANUAL".equals(sourceType)) {
            UUID eventId = insertSource(merchant, surveyId, sourceType, sourceKey, revisionHint);
            recordEvaluation(merchant, surveyId, eventId, "NO_SUBSCRIPTION", null, "NO_ACTIVE_SUBSCRIPTION");
            throw ApiFailure.conflict("NO_SUBSCRIPTION", "No active subscription for survey");
        }

        boolean open = jdbc.sql("""
                SELECT 1 FROM survey_session
                WHERE merchant_id = :m AND id = :id AND status = 'ACTIVE'
                  AND clock_timestamp() < intake_until
                """).param("m", merchant).param("id", surveyId).query(Integer.class).optional().isPresent();
        if (!open) {
            UUID eventId = insertSource(merchant, surveyId, sourceType, sourceKey, revisionHint);
            recordEvaluation(merchant, surveyId, eventId, "EXPIRED", null, "SURVEY_WINDOW_CLOSED");
            throw ApiFailure.conflict("SURVEY_WINDOW_CLOSED", "Survey intake window is closed");
        }

        List<UUID> revisions = revisionIds == null || revisionIds.isEmpty()
                ? jdbc.sql("""
                        SELECT revision_id FROM survey_revision
                        WHERE merchant_id = :m AND survey_id = :survey ORDER BY revision_id
                        """).param("m", merchant).param("survey", surveyId).query(UUID.class).list()
                : revisionIds;
        if (revisions.isEmpty()) {
            UUID eventId = insertSource(merchant, surveyId, sourceType, sourceKey, revisionHint);
            recordEvaluation(merchant, surveyId, eventId, "INSUFFICIENT_EVIDENCE", null, "NO_REVISIONS");
            throw ApiFailure.invalid("At least one revision is required");
        }
        for (UUID revisionId : revisions) {
            boolean allowed = jdbc.sql("""
                    SELECT 1 FROM survey_revision
                    WHERE merchant_id = :m AND survey_id = :survey AND revision_id = :r
                    """).param("m", merchant).param("survey", surveyId).param("r", revisionId)
                    .query(Integer.class).optional().isPresent();
            if (!allowed) {
                throw ApiFailure.invalid("revisionId is not in survey whitelist");
            }
        }

        UUID eventId = insertSource(merchant, surveyId, sourceType, sourceKey, revisionHint);
        UUID ticketId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO ticket
                (merchant_id, id, survey_id, objective, status, source_event_id, deadline_at, created_by)
                VALUES (:m, :id, :survey, :obj, 'CREATED', :event,
                        clock_timestamp() + make_interval(mins => 30), :actor)
                """).param("m", merchant).param("id", ticketId).param("survey", surveyId)
                .param("obj", objective == null || objective.isBlank() ? "Research survey feedback" : objective)
                .param("event", eventId).param("actor", actor).update();
        for (UUID revisionId : revisions) {
            jdbc.sql("""
                    INSERT INTO ticket_revision (merchant_id, ticket_id, survey_id, revision_id)
                    VALUES (:m, :t, :survey, :r)
                    """).param("m", merchant).param("t", ticketId).param("survey", surveyId)
                    .param("r", revisionId).update();
        }
        jdbc.sql("""
                UPDATE ticket SET status = 'QUEUED', updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", ticketId).update();
        recordEvaluation(merchant, surveyId, eventId, "ACCEPTED", ticketId, null);
        return ticketId;
    }

    /**
     * U1-4: create one research ticket when a survey enters CLOSING. Source type is not MANUAL.
     * Deduped by survey. Runs in its own transaction so a rejection or SQL failure cannot abort the
     * survey status change. Callers that change survey status invoke this after that change commits,
     * so the new transaction can see CLOSING and the still-active subscription.
     * When the agent platform is unreachable, the attempt is rolled back, a DEFERRED evaluation is
     * committed, and {@link #scanDeferredClosingTriggers(int)} retries with backoff until the
     * closing deadline.
     */
    public UUID triggerSurveyClosing(UUID merchant, UUID surveyId, UUID actor) {
        try {
            return requiresNew.execute(status -> createClosingTicket(merchant, surveyId, actor));
        } catch (ApiFailure ex) {
            if (REASON_PLATFORM_UNAVAILABLE.equals(ex.code())) {
                requiresNew.executeWithoutResult(status -> recordPlatformUnavailable(merchant, surveyId, actor));
                LOG.warn("survey_closing_trigger_deferred survey={} reason={}", surveyId, ex.code());
                return null;
            }
            LOG.warn("survey_closing_trigger_failed survey={} code={}", surveyId, ex.code());
            return null;
        } catch (RuntimeException ex) {
            ApiFailure unavailable = findUnavailable(ex);
            if (unavailable != null) {
                requiresNew.executeWithoutResult(status -> recordPlatformUnavailable(merchant, surveyId, actor));
                LOG.warn("survey_closing_trigger_deferred survey={} reason={}", surveyId, unavailable.code());
                return null;
            }
            LOG.warn("survey_closing_trigger_failed survey={} type={}", surveyId, ex.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Retry CLOSING surveys that deferred because the agent platform was unreachable, and expire
     * deferred attempts past {@code closing_deadline_at}. Returns how many surveys were attempted
     * (success, still deferred, or expired).
     */
    public int scanDeferredClosingTriggers(int limit) {
        int capped = Math.max(1, Math.min(limit, 100));
        var due = jdbc.sql("""
                SELECT s.merchant_id, s.id, s.created_by,
                       (clock_timestamp() < s.closing_deadline_at) AS in_window
                FROM survey_session s
                WHERE s.status = 'CLOSING'
                  AND NOT EXISTS (
                        SELECT 1 FROM ticket t
                        JOIN source_event e ON e.merchant_id = t.merchant_id AND e.id = t.source_event_id
                        WHERE t.merchant_id = s.merchant_id AND t.survey_id = s.id
                          AND e.source_type = :type
                  )
                  AND EXISTS (
                        SELECT 1 FROM source_event e
                        WHERE e.merchant_id = s.merchant_id AND e.survey_id = s.id
                          AND e.source_type = :type
                          AND (
                                SELECT te.reason_code FROM trigger_evaluation te
                                WHERE te.merchant_id = e.merchant_id AND te.source_event_id = e.id
                                ORDER BY te.created_at DESC LIMIT 1
                          ) = :reason
                  )
                ORDER BY s.closing_deadline_at
                LIMIT :limit
                """).param("type", SURVEY_CLOSING).param("reason", REASON_PLATFORM_UNAVAILABLE)
                .param("limit", capped)
                .query((rs, i) -> new Object[] {
                        rs.getObject("merchant_id", UUID.class),
                        rs.getObject("id", UUID.class),
                        rs.getObject("created_by", UUID.class),
                        rs.getBoolean("in_window")
                }).list();
        int attempted = 0;
        for (Object[] row : due) {
            UUID merchant = (UUID) row[0];
            UUID surveyId = (UUID) row[1];
            UUID actor = (UUID) row[2];
            boolean inWindow = Boolean.TRUE.equals(row[3]);
            if (!inWindow) {
                requiresNew.executeWithoutResult(status -> expireDeferredClosing(merchant, surveyId));
                attempted++;
                continue;
            }
            if (!backoffElapsed(merchant, surveyId)) {
                continue;
            }
            triggerSurveyClosing(merchant, surveyId, actor);
            attempted++;
        }
        return attempted;
    }

    private boolean backoffElapsed(UUID merchant, UUID surveyId) {
        var latest = jdbc.sql("""
                SELECT te.created_at
                FROM source_event e
                JOIN trigger_evaluation te ON te.merchant_id = e.merchant_id AND te.source_event_id = e.id
                WHERE e.merchant_id = :m AND e.survey_id = :s AND e.source_type = :type
                  AND te.reason_code = :reason
                ORDER BY te.created_at DESC
                LIMIT 1
                """).param("m", merchant).param("s", surveyId).param("type", SURVEY_CLOSING)
                .param("reason", REASON_PLATFORM_UNAVAILABLE)
                .query(OffsetDateTime.class).optional().orElse(null);
        if (latest == null) {
            return true;
        }
        int attempts = jdbc.sql("""
                SELECT COUNT(*)::int FROM source_event e
                JOIN trigger_evaluation te ON te.merchant_id = e.merchant_id AND te.source_event_id = e.id
                WHERE e.merchant_id = :m AND e.survey_id = :s AND e.source_type = :type
                  AND te.reason_code = :reason
                """).param("m", merchant).param("s", surveyId).param("type", SURVEY_CLOSING)
                .param("reason", REASON_PLATFORM_UNAVAILABLE).query(Integer.class).single();
        long delayMs = closingRetryBase.toMillis();
        for (int i = 1; i < attempts; i++) {
            delayMs = Math.min(delayMs * 2, closingRetryCap.toMillis());
        }
        return !latest.plus(Duration.ofMillis(delayMs)).isAfter(OffsetDateTime.now());
    }

    private void expireDeferredClosing(UUID merchant, UUID surveyId) {
        String sourceKey = surveyId.toString();
        UUID eventId = jdbc.sql("""
                SELECT id FROM source_event
                WHERE merchant_id = :m AND survey_id = :survey AND source_type = :type AND source_key = :key
                """).param("m", merchant).param("survey", surveyId).param("type", SURVEY_CLOSING)
                .param("key", sourceKey).query(UUID.class).optional().orElse(null);
        if (eventId == null) {
            eventId = insertSource(merchant, surveyId, SURVEY_CLOSING, sourceKey, null);
        }
        UUID priorTicket = jdbc.sql("""
                SELECT ticket_id FROM trigger_evaluation
                WHERE merchant_id = :m AND source_event_id = :e AND ticket_id IS NOT NULL
                ORDER BY created_at DESC LIMIT 1
                """).param("m", merchant).param("e", eventId).query(UUID.class).optional().orElse(null);
        if (priorTicket != null) {
            return;
        }
        String latestReason = latestClosingReason(merchant, eventId);
        if ("SURVEY_WINDOW_CLOSED".equals(latestReason)) {
            return;
        }
        recordEvaluation(merchant, surveyId, eventId, "EXPIRED", null, "SURVEY_WINDOW_CLOSED");
    }

    private void recordPlatformUnavailable(UUID merchant, UUID surveyId, UUID actor) {
        String sourceKey = surveyId.toString();
        UUID eventId = jdbc.sql("""
                SELECT id FROM source_event
                WHERE merchant_id = :m AND survey_id = :survey AND source_type = :type AND source_key = :key
                """).param("m", merchant).param("survey", surveyId).param("type", SURVEY_CLOSING)
                .param("key", sourceKey).query(UUID.class).optional()
                .orElseGet(() -> insertSource(merchant, surveyId, SURVEY_CLOSING, sourceKey, null));
        UUID priorTicket = jdbc.sql("""
                SELECT ticket_id FROM trigger_evaluation
                WHERE merchant_id = :m AND source_event_id = :e AND ticket_id IS NOT NULL
                ORDER BY created_at DESC LIMIT 1
                """).param("m", merchant).param("e", eventId).query(UUID.class).optional().orElse(null);
        if (priorTicket != null) {
            return;
        }
        recordEvaluation(merchant, surveyId, eventId, "DEFERRED", null, REASON_PLATFORM_UNAVAILABLE);
    }

    private UUID createClosingTicket(UUID merchant, UUID surveyId, UUID actor) {
        String sourceKey = surveyId.toString();
        var survey = jdbc.sql("""
                SELECT status, created_by,
                       (clock_timestamp() < closing_deadline_at) AS in_closing_window
                FROM survey_session WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", surveyId)
                .query((rs, i) -> new Object[] {
                        rs.getString("status"),
                        rs.getObject("created_by", UUID.class),
                        rs.getBoolean("in_closing_window")
                }).optional().orElse(null);
        if (survey == null) {
            return null;
        }
        UUID createdBy = actor != null ? actor : (UUID) survey[1];
        String status = String.valueOf(survey[0]);
        boolean inClosingWindow = Boolean.TRUE.equals(survey[2]);

        var existing = jdbc.sql("""
                SELECT id FROM source_event
                WHERE merchant_id = :m AND survey_id = :survey AND source_type = :type AND source_key = :key
                """).param("m", merchant).param("survey", surveyId).param("type", SURVEY_CLOSING)
                .param("key", sourceKey).query(UUID.class).optional();
        if (existing.isPresent()) {
            UUID eventId = existing.get();
            UUID priorTicket = jdbc.sql("""
                    SELECT ticket_id FROM trigger_evaluation
                    WHERE merchant_id = :m AND source_event_id = :e AND ticket_id IS NOT NULL
                    ORDER BY created_at DESC LIMIT 1
                    """).param("m", merchant).param("e", eventId).query(UUID.class).optional().orElse(null);
            if (priorTicket != null) {
                if ("CLOSED".equals(status) || !inClosingWindow) {
                    recordEvaluation(merchant, surveyId, eventId, "EXPIRED", null, "SURVEY_WINDOW_CLOSED");
                    return null;
                }
                recordEvaluation(merchant, surveyId, eventId, "DEDUPED", priorTicket, "SOURCE_DEDUPED");
                return priorTicket;
            }
            if ("CLOSED".equals(status) || !inClosingWindow) {
                recordEvaluation(merchant, surveyId, eventId, "EXPIRED", null, "SURVEY_WINDOW_CLOSED");
                return null;
            }
            String latestReason = latestClosingReason(merchant, eventId);
            if (!REASON_PLATFORM_UNAVAILABLE.equals(latestReason)) {
                // Terminal rejection already recorded (no subscription, no revisions, …).
                return null;
            }
            return finishClosingTicket(merchant, surveyId, eventId, createdBy);
        }

        boolean subscribed = jdbc.sql("""
                SELECT 1 FROM subscription
                WHERE merchant_id = :m AND survey_id = :survey AND status = 'ACTIVE'
                """).param("m", merchant).param("survey", surveyId).query(Integer.class).optional().isPresent();
        if (!subscribed) {
            UUID eventId = insertSource(merchant, surveyId, SURVEY_CLOSING, sourceKey, null);
            recordEvaluation(merchant, surveyId, eventId, "NO_SUBSCRIPTION", null, "NO_ACTIVE_SUBSCRIPTION");
            return null;
        }

        if (!"CLOSING".equals(status) || !inClosingWindow) {
            UUID eventId = insertSource(merchant, surveyId, SURVEY_CLOSING, sourceKey, null);
            recordEvaluation(merchant, surveyId, eventId, "EXPIRED", null, "SURVEY_WINDOW_CLOSED");
            return null;
        }

        List<UUID> revisions = jdbc.sql("""
                SELECT revision_id FROM survey_revision
                WHERE merchant_id = :m AND survey_id = :survey ORDER BY revision_id
                """).param("m", merchant).param("survey", surveyId).query(UUID.class).list();
        if (revisions.isEmpty()) {
            UUID eventId = insertSource(merchant, surveyId, SURVEY_CLOSING, sourceKey, null);
            recordEvaluation(merchant, surveyId, eventId, "INSUFFICIENT_EVIDENCE", null, "NO_REVISIONS");
            return null;
        }

        UUID eventId = insertSource(merchant, surveyId, SURVEY_CLOSING, sourceKey, null);
        return finishClosingTicket(merchant, surveyId, eventId, createdBy);
    }

    private UUID finishClosingTicket(UUID merchant, UUID surveyId, UUID eventId, UUID createdBy) {
        List<UUID> revisions = jdbc.sql("""
                SELECT revision_id FROM survey_revision
                WHERE merchant_id = :m AND survey_id = :survey ORDER BY revision_id
                """).param("m", merchant).param("survey", surveyId).query(UUID.class).list();
        if (revisions.isEmpty()) {
            recordEvaluation(merchant, surveyId, eventId, "INSUFFICIENT_EVIDENCE", null, "NO_REVISIONS");
            return null;
        }
        UUID ticketId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO ticket
                (merchant_id, id, survey_id, objective, status, source_event_id, deadline_at, created_by)
                VALUES (:m, :id, :survey, :obj, 'CREATED', :event,
                        clock_timestamp() + make_interval(mins => 30), :actor)
                """).param("m", merchant).param("id", ticketId).param("survey", surveyId)
                .param("obj", "Research survey feedback").param("event", eventId).param("actor", createdBy).update();
        for (UUID revisionId : revisions) {
            jdbc.sql("""
                    INSERT INTO ticket_revision (merchant_id, ticket_id, survey_id, revision_id)
                    VALUES (:m, :t, :survey, :r)
                    """).param("m", merchant).param("t", ticketId).param("survey", surveyId)
                    .param("r", revisionId).update();
        }
        jdbc.sql("""
                UPDATE ticket SET status = 'QUEUED', updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", ticketId).update();
        recordEvaluation(merchant, surveyId, eventId, "ACCEPTED", ticketId, null);
        assignments.allocate(merchant, surveyId, ticketId, "survey-closing");
        return ticketId;
    }

    private String latestClosingReason(UUID merchant, UUID eventId) {
        return jdbc.sql("""
                SELECT reason_code FROM trigger_evaluation
                WHERE merchant_id = :m AND source_event_id = :e
                ORDER BY created_at DESC LIMIT 1
                """).param("m", merchant).param("e", eventId).query(String.class).optional().orElse(null);
    }

    private static ApiFailure findUnavailable(Throwable ex) {
        for (Throwable cursor = ex; cursor != null; cursor = cursor.getCause()) {
            if (cursor instanceof ApiFailure failure && REASON_PLATFORM_UNAVAILABLE.equals(failure.code())) {
                return failure;
            }
        }
        return null;
    }

    private UUID insertSource(UUID merchant, UUID surveyId, String sourceType, String sourceKey, UUID revisionId) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO source_event
                (merchant_id, id, survey_id, source_type, source_key, revision_id, occurred_at)
                VALUES (:m, :id, :survey, :type, :key, :revision, clock_timestamp())
                ON CONFLICT (merchant_id, survey_id, source_type, source_key) DO NOTHING
                """).param("m", merchant).param("id", id).param("survey", surveyId)
                .param("type", sourceType).param("key", sourceKey).param("revision", revisionId).update();
        return jdbc.sql("""
                SELECT id FROM source_event
                WHERE merchant_id = :m AND survey_id = :survey AND source_type = :type AND source_key = :key
                """).param("m", merchant).param("survey", surveyId).param("type", sourceType)
                .param("key", sourceKey).query(UUID.class).single();
    }

    private void recordEvaluation(UUID merchant, UUID surveyId, UUID eventId, String disposition,
                                  UUID ticketId, String reason) {
        jdbc.sql("""
                INSERT INTO trigger_evaluation
                (merchant_id, id, survey_id, source_event_id, rule_version, disposition, ticket_id, reason_code)
                VALUES (:m, :id, :survey, :event, :rule, :disp, :ticket, :reason)
                """).param("m", merchant).param("id", UUID.randomUUID()).param("survey", surveyId)
                .param("event", eventId).param("rule", RULE_VERSION).param("disp", disposition)
                .param("ticket", ticketId).param("reason", reason).update();
    }
}
