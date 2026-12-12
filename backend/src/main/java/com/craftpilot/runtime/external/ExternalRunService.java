package com.craftpilot.runtime.external;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.runtime.checkpoint.CheckpointService;
import com.craftpilot.runtime.context.ContextBuilder;
import com.craftpilot.runtime.ledger.OrphanRecovery;
import com.craftpilot.runtime.platform.AgentPlatformProperties;
import com.craftpilot.runtime.release.AgentSpecResolver;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lifecycle of {@code launch-research-lg} runs for external workers (contract section 3): claim, heartbeat, abandon,
 * and the per-call run check (contract 2.3, step 2). Only {@code launch-research-lg} runs are ever handed out, and
 * never in CANCEL_REQUESTED: cancellations are finished by the Java worker. Tokens are never logged.
 */
@Service
public class ExternalRunService {
    private static final Logger LOG = LoggerFactory.getLogger(ExternalRunService.class);
    private static final Pattern WORKER_ID = Pattern.compile("[A-Za-z0-9._:-]{1,80}");
    private static final Pattern REASON = Pattern.compile("[A-Z0-9_]{1,40}");
    /** Runs past their deadline found while claiming are failed; stop after this many in one call. */
    private static final int MAX_EXPIRED_PER_CLAIM = 20;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final RunTokenService tokens;
    private final AgentSpecResolver specs;
    private final CheckpointService checkpoints;
    private final OrphanRecovery orphans;
    private final ContextBuilder contexts;
    private final Duration leaseTtl;

    public ExternalRunService(JdbcClient jdbc, TransactionTemplate tx, RunTokenService tokens,
                              AgentSpecResolver specs, CheckpointService checkpoints, OrphanRecovery orphans,
                              ContextBuilder contexts,
                              @Value("${craftpilot.runtime.lease-seconds:30}") long leaseSeconds) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.tokens = tokens;
        this.specs = specs;
        this.checkpoints = checkpoints;
        this.orphans = orphans;
        this.contexts = contexts;
        this.leaseTtl = Duration.ofSeconds(leaseSeconds);
    }

    /** Claims the oldest claimable lg run for {@code workerId}; empty when there is none. */
    public Optional<Map<String, Object>> claim(String workerId) {
        if (workerId == null || !WORKER_ID.matcher(workerId).matches()) {
            throw ApiFailure.invalid("workerId must be 1-80 characters of [A-Za-z0-9._:-]");
        }
        for (int i = 0; i < MAX_EXPIRED_PER_CLAIM; i++) {
            // claim and hand-out in one transaction: a failure while building the reply leaves nothing claimed
            Map<String, Object> result = tx.execute(status -> {
                Claimed claimed = claimOne(workerId);
                if (claimed == null) {
                    return Map.<String, Object>of();
                }
                if ("RECOVERING".equals(claimed.status())) {
                    // the previous worker died or lost its lease: clean up the model call it may have left in flight
                    orphans.recover(claimed.merchantId(), claimed.surveyId(), claimed.runId(), claimed.leaseEpoch());
                }
                if (claimed.pastDeadline()) {
                    failPastDeadline(claimed);
                    return null; // look for the next one
                }
                return handOut(claimed, workerId);
            });
            if (result != null) {
                return result.isEmpty() ? Optional.empty() : Optional.of(result);
            }
        }
        return Optional.empty();
    }

    private record Claimed(UUID merchantId, UUID runId, UUID surveyId, UUID ticketId, long leaseEpoch,
                           String status, OffsetDateTime leaseUntil, boolean pastDeadline) {}

    /** Same claim as RunWorker.claimOne, restricted to lg runs and without CANCEL_REQUESTED. */
    private Claimed claimOne(String workerId) {
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT merchant_id, id
                    FROM agent_run
                    WHERE workflow_id = 'launch-research-lg'
                      AND (
                        status = 'QUEUED'
                        OR (status IN ('RUNNING','RECOVERING') AND lease_until < clock_timestamp())
                      )
                    ORDER BY created_at
                    FOR UPDATE SKIP LOCKED
                    LIMIT 1
                )
                UPDATE agent_run r
                SET status = CASE WHEN r.status = 'QUEUED' THEN 'RUNNING' ELSE 'RECOVERING' END,
                    lease_owner = :owner,
                    lease_epoch = r.lease_epoch + 1,
                    lease_until = clock_timestamp() + make_interval(secs => :leaseSeconds),
                    started_at = COALESCE(r.started_at, clock_timestamp()),
                    updated_at = clock_timestamp(),
                    version = r.version + 1
                FROM candidate c
                WHERE r.merchant_id = c.merchant_id AND r.id = c.id
                RETURNING r.merchant_id, r.id, r.survey_id, r.ticket_id, r.lease_epoch, r.status, r.lease_until,
                          r.execution_deadline <= clock_timestamp() AS past_deadline
                """)
                .param("owner", workerId)
                .param("leaseSeconds", leaseTtl.toSeconds())
                .query((rs, i) -> new Claimed(
                        rs.getObject("merchant_id", UUID.class),
                        rs.getObject("id", UUID.class),
                        rs.getObject("survey_id", UUID.class),
                        rs.getObject("ticket_id", UUID.class),
                        rs.getLong("lease_epoch"),
                        rs.getString("status"),
                        rs.getObject("lease_until", OffsetDateTime.class),
                        rs.getBoolean("past_deadline")))
                .optional().orElse(null);
    }

    private void failPastDeadline(Claimed claimed) {
        failRun(claimed.merchantId(), claimed.surveyId(), claimed.runId(), claimed.ticketId(),
                claimed.leaseEpoch(), "DEADLINE");
        LOG.info("external_run_deadline_at_claim run={}", claimed.runId());
    }

    /**
     * Same terminal writes as AgentLoop.fail (run, ticket, RUN_FAILED event), but fenced on the lease epoch: a
     * worker that lost the run cannot fail it for the worker that took it over. Returns whether the run was failed.
     */
    public boolean failRun(UUID merchant, UUID surveyId, UUID runId, UUID ticketId, long epoch, String reason) {
        int updated = jdbc.sql("""
                UPDATE agent_run SET status = 'FAILED', terminal_reason = :reason, version = version + 1,
                       updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :run AND lease_epoch = :epoch
                  AND status IN ('RUNNING','RECOVERING')
                """).param("m", merchant).param("run", runId).param("epoch", epoch).param("reason", reason)
                .update();
        if (updated == 0) {
            return false;
        }
        jdbc.sql("""
                UPDATE ticket SET status = 'FAILED', terminal_reason = :reason, version = version + 1,
                       updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :t AND status NOT IN ('COMPLETED','CANCELLED','EXPIRED')
                """).param("m", merchant).param("t", ticketId).param("reason", reason).update();
        checkpoints.appendEvent(merchant, surveyId, runId, "RUN_FAILED", Map.of("reason", reason));
        return true;
    }

    /** {@link #requireActive}, and a run found past its deadline is failed (DEADLINE) before the 409. */
    public void requireActiveFailingDeadline(RunTokenClaims claims) {
        try {
            requireActive(claims);
        } catch (ApiFailure ex) {
            if ("DEADLINE".equals(ex.code())) {
                tx.executeWithoutResult(status -> failRun(claims.merchantId(), claims.surveyId(), claims.runId(),
                        claims.ticketId(), claims.leaseEpoch(), "DEADLINE"));
            }
            throw ex;
        }
    }

    /** The merchant user tools act as: the ticket's creator, as RunWorker.resolveActor. */
    public UUID actor(RunTokenClaims claims) {
        return jdbc.sql("SELECT created_by FROM ticket WHERE merchant_id = :m AND id = :id")
                .param("m", claims.merchantId()).param("id", claims.ticketId()).query(UUID.class).single();
    }

    private Map<String, Object> handOut(Claimed claimed, String workerId) {
        UUID m = claimed.merchantId();
        UUID taskId = researchTask(claimed);
        var ticket = jdbc.sql("SELECT objective FROM ticket WHERE merchant_id = :m AND id = :t")
                .param("m", m).param("t", claimed.ticketId()).query(String.class).single();
        List<UUID> revisions = jdbc.sql("""
                SELECT revision_id FROM ticket_revision WHERE merchant_id = :m AND ticket_id = :t ORDER BY revision_id
                """).param("m", m).param("t", claimed.ticketId()).query(UUID.class).list();
        Map<String, Object> limits = jdbc.sql("""
                SELECT max_turns, max_tool_calls, token_budget FROM agent_run WHERE merchant_id = :m AND id = :run
                """).param("m", m).param("run", claimed.runId()).query((rs, i) -> {
                    Map<String, Object> l = new LinkedHashMap<>();
                    l.put("maxTurns", rs.getInt("max_turns"));
                    l.put("maxToolCalls", rs.getInt("max_tool_calls"));
                    l.put("tokenBudget", rs.getInt("token_budget"));
                    return l;
                }).single();
        limits.put("leaseSeconds", leaseTtl.toSeconds());
        AgentSpecResolver.ResolvedSpec spec = specs.research();

        String token = tokens.issue(new RunTokenClaims(m, claimed.runId(), claimed.surveyId(), claimed.ticketId(),
                taskId, claimed.leaseEpoch(), workerId, claimed.leaseUntil().toInstant().toEpochMilli(), revisions));
        checkpoints.appendEvent(m, claimed.surveyId(), claimed.runId(), "EXTERNAL_WORKER_CLAIMED", Map.of(
                "workerId", workerId, "leaseEpoch", claimed.leaseEpoch(), "status", claimed.status()));
        LOG.info("external_run_claimed run={} worker={} epoch={} status={}", claimed.runId(), workerId,
                claimed.leaseEpoch(), claimed.status());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", claimed.runId());
        out.put("leaseEpoch", claimed.leaseEpoch());
        out.put("leaseUntil", claimed.leaseUntil().toInstant());
        out.put("runToken", token);
        out.put("resumed", "RECOVERING".equals(claimed.status()));
        out.put("objective", ticket);
        // the first user message of the Java loop, recomputed by it every turn (evidence / issue counts)
        out.put("taskMessage", contexts.taskMessage(m, claimed.surveyId(), claimed.ticketId(), ticket));
        out.put("revisionIds", revisions);
        out.put("prompt", Map.of("specId", spec.id(), "version", spec.version(),
                "contentHash", spec.contentHash(), "instructions", spec.instructions()));
        out.put("limits", limits);
        return out;
    }

    /** The research task created with the run (logical key research-main), as RunWorker.ensureResearchTask. */
    private UUID researchTask(Claimed claimed) {
        return jdbc.sql("""
                SELECT id FROM agent_task WHERE merchant_id = :m AND run_id = :run AND logical_key = 'research-main'
                """).param("m", claimed.merchantId()).param("run", claimed.runId()).query(UUID.class)
                .optional().orElseGet(() -> {
                    UUID id = UUID.randomUUID();
                    jdbc.sql("""
                            INSERT INTO agent_task
                            (merchant_id, id, survey_id, run_id, logical_key, node_id, agent_spec_id, status, started_at)
                            VALUES (:m, :id, :survey, :run, 'research-main', 'research', 'research-agent-r3',
                                    'RUNNING', clock_timestamp())
                            """).param("m", claimed.merchantId()).param("id", id)
                            .param("survey", claimed.surveyId()).param("run", claimed.runId()).update();
                    return id;
                });
    }

    /**
     * Extends the lease (same conditions as RunWorker.renewOutcome, for this token's worker and epoch) and issues a
     * fresh token; otherwise 409 with the reason from {@link #requireActive}.
     */
    public Map<String, Object> heartbeat(String token, UUID runId) {
        RunTokenClaims claims = verify(token, runId);
        OffsetDateTime until = jdbc.sql("""
                UPDATE agent_run
                SET lease_until = clock_timestamp() + make_interval(secs => :leaseSeconds),
                    updated_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :id AND lease_owner = :owner AND lease_epoch = :epoch
                  AND lease_until > clock_timestamp()
                  AND status IN ('RUNNING','RECOVERING')
                  AND execution_deadline > clock_timestamp()
                RETURNING lease_until
                """).param("m", claims.merchantId()).param("id", claims.runId()).param("owner", claims.workerId())
                .param("epoch", claims.leaseEpoch()).param("leaseSeconds", leaseTtl.toSeconds())
                .query(OffsetDateTime.class).optional().orElse(null);
        if (until == null) {
            requireActive(claims);
            // active a moment ago but not renewed: the lease ran out in between
            throw ApiFailure.conflict("LEASE_FENCE", "Lease is no longer held by this worker");
        }
        String renewed = tokens.issue(new RunTokenClaims(claims.merchantId(), claims.runId(), claims.surveyId(),
                claims.ticketId(), claims.taskId(), claims.leaseEpoch(), claims.workerId(),
                until.toInstant().toEpochMilli(), claims.revisionIds()));
        return Map.of("leaseUntil", until.toInstant(), "runToken", renewed);
    }

    /** Gives the lease up without changing the run status; the next claim recovers the run (RECOVERING). */
    public void abandon(String token, UUID runId, String reason) {
        RunTokenClaims claims = verify(token, runId);
        String why = reason == null || reason.isBlank() ? "UNSPECIFIED" : reason.strip();
        if (!REASON.matcher(why).matches()) {
            throw ApiFailure.invalid("reason must be 1-40 characters of [A-Z0-9_]");
        }
        tx.executeWithoutResult(status -> {
            requireActive(claims);
            int updated = jdbc.sql("""
                    UPDATE agent_run SET lease_until = clock_timestamp(), updated_at = clock_timestamp()
                    WHERE merchant_id = :m AND id = :id AND lease_owner = :owner AND lease_epoch = :epoch
                      AND status IN ('RUNNING','RECOVERING')
                    """).param("m", claims.merchantId()).param("id", claims.runId())
                    .param("owner", claims.workerId()).param("epoch", claims.leaseEpoch()).update();
            if (updated != 1) {
                throw ApiFailure.conflict("LEASE_FENCE", "Lease is no longer held by this worker");
            }
            checkpoints.appendEvent(claims.merchantId(), claims.surveyId(), claims.runId(), "WORKER_ABANDONED",
                    Map.of("workerId", claims.workerId(), "leaseEpoch", claims.leaseEpoch(), "reason", why));
        });
        LOG.info("external_run_abandoned run={} worker={} epoch={} reason={}", claims.runId(), claims.workerId(),
                claims.leaseEpoch(), why);
    }

    /** Contract 2.3, step 1: signature and expiry, and the token must be for the run in the path. */
    public RunTokenClaims verify(String token, UUID runId) {
        RunTokenClaims claims = tokens.verify(token);
        if (!claims.runId().equals(runId)) {
            throw ApiFailure.unauthenticated("RUN_TOKEN_INVALID", "Run token is invalid or expired");
        }
        return claims;
    }

    /**
     * Contract 2.3, step 2: the run must be active, held by this token's worker and epoch with a live lease, and
     * before its deadline. Otherwise 409: RUN_CANCELLED, RUN_NOT_ACTIVE, LEASE_FENCE or DEADLINE (in that order).
     */
    public void requireActive(RunTokenClaims claims) {
        var row = jdbc.sql("""
                SELECT status, lease_epoch, lease_owner,
                       lease_until > clock_timestamp() AS live,
                       execution_deadline > clock_timestamp() AS before_deadline,
                       workflow_id
                FROM agent_run WHERE merchant_id = :m AND id = :id
                """).param("m", claims.merchantId()).param("id", claims.runId())
                .query((rs, i) -> new RunState(rs.getString("status"), rs.getLong("lease_epoch"),
                        rs.getString("lease_owner"), rs.getBoolean("live"), rs.getBoolean("before_deadline"),
                        rs.getString("workflow_id")))
                .optional().orElse(null);
        if (row == null) {
            throw ApiFailure.conflict("RUN_NOT_ACTIVE", "Run is not active");
        }
        if (List.of("CANCEL_REQUESTED", "CANCELLED").contains(row.status())) {
            throw ApiFailure.conflict("RUN_CANCELLED", "Run was cancelled");
        }
        if (!List.of("RUNNING", "RECOVERING").contains(row.status())) {
            throw ApiFailure.conflict("RUN_NOT_ACTIVE", "Run is not active");
        }
        if (AgentPlatformProperties.WORKFLOW.equals(row.workflowId())) {
            // U4-3: the agent platform holds the lease and the deadline of these runs and fences its own workers;
            // the row here is a pointer, so only its status is checked (the signed token is the platform's word)
            return;
        }
        if (row.leaseEpoch() != claims.leaseEpoch() || !claims.workerId().equals(row.leaseOwner()) || !row.live()) {
            throw ApiFailure.conflict("LEASE_FENCE", "Lease is no longer held by this worker");
        }
        if (!row.beforeDeadline()) {
            throw ApiFailure.conflict("DEADLINE", "Run is past its deadline");
        }
    }

    private record RunState(String status, long leaseEpoch, String leaseOwner, boolean live,
                            boolean beforeDeadline, String workflowId) {}
}
