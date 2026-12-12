package com.craftpilot.runtime.ledger;

import com.craftpilot.runtime.checkpoint.CheckpointService;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Cleans up after a worker that died in the middle of a model call. Its turn stays REQUESTED and its reservation
 * HELD, and nothing will ever settle or release them. Called inside the claim transaction whenever a run is claimed
 * as RECOVERING (Java {@code RunWorker} and external workers alike): the previous owner's lease has expired, so
 * nothing it left in flight can still be committed. Its REQUESTED turns become ABANDONED, its HELD reservations
 * become UNKNOWN and their reserved tokens and cost go back to the run, and an ORPHANS_RECOVERED event records what
 * was done.
 *
 * <p>UNKNOWN rather than RELEASED because the call may in fact have reached the provider. If a thread of this
 * process is still running that call (the worker process died, the Java gateway thread did not), it settles late
 * against the UNKNOWN reservation and the actual usage is charged and ledgered ({@link BudgetService#settleModel}).
 */
@Component
public class OrphanRecovery {
    private static final Logger LOG = LoggerFactory.getLogger(OrphanRecovery.class);

    private final JdbcClient jdbc;
    private final CheckpointService checkpoints;

    public OrphanRecovery(JdbcClient jdbc, CheckpointService checkpoints) {
        this.jdbc = jdbc;
        this.checkpoints = checkpoints;
    }

    /** Run inside the transaction that claimed {@code runId} as RECOVERING (the run row is locked). */
    public void recover(UUID merchant, UUID surveyId, UUID runId, long newEpoch) {
        String status = jdbc.sql("""
                SELECT status FROM agent_run WHERE merchant_id = :m AND id = :run
                """).param("m", merchant).param("run", runId).query(String.class).optional().orElse("");
        if ("WAITING_FOLLOWUP".equals(status) || "WAITING_APPROVAL".equals(status)) {
            return;
        }
        int turns = jdbc.sql("""
                UPDATE agent_turn SET status = 'ABANDONED', completed_at = clock_timestamp()
                WHERE merchant_id = :m AND run_id = :run AND status = 'REQUESTED'
                """).param("m", merchant).param("run", runId).update();
        Object[] held = jdbc.sql("""
                WITH orphan AS (
                    UPDATE budget_reservation SET status = 'UNKNOWN'
                    WHERE merchant_id = :m AND run_id = :run AND status = 'HELD'
                    RETURNING tokens_reserved, cost_reserved_usd
                )
                SELECT COUNT(*), COALESCE(SUM(tokens_reserved), 0), COALESCE(SUM(cost_reserved_usd), 0) FROM orphan
                """).param("m", merchant).param("run", runId)
                .query((rs, i) -> new Object[] {rs.getInt(1), rs.getInt(2), rs.getBigDecimal(3)}).single();
        int reservations = (Integer) held[0];
        int tokens = (Integer) held[1];
        BigDecimal cost = (BigDecimal) held[2];
        if (reservations > 0) {
            jdbc.sql("""
                    UPDATE agent_run SET tokens_used = GREATEST(0, tokens_used - :t),
                           cost_used_usd = GREATEST(0, cost_used_usd - :c), updated_at = clock_timestamp()
                    WHERE merchant_id = :m AND id = :run
                    """).param("m", merchant).param("run", runId).param("t", tokens).param("c", cost).update();
        }
        if (turns == 0 && reservations == 0) {
            return;
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("turns", turns);
        event.put("reservations", reservations);
        event.put("tokens", tokens);
        event.put("costUsd", cost);
        event.put("leaseEpoch", newEpoch);
        checkpoints.appendEvent(merchant, surveyId, runId, "ORPHANS_RECOVERED", event);
        LOG.info("runtime_orphans_recovered run={} epoch={} turns={} reservations={} tokens={}", runId, newEpoch,
                turns, reservations, tokens);
    }
}
