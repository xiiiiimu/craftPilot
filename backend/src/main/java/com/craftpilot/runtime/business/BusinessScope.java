package com.craftpilot.runtime.business;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Run scope of a {@link BusinessPort} call (contract 3.2): the business side uses these values as SQL conditions and
 * never trusts a merchant, survey or revision passed elsewhere. {@code revisionIds} is the ticket's authorized
 * revision list in database order ({@code ORDER BY revision_id}); {@code actor} is the ticket creator.
 */
public record BusinessScope(UUID merchantId, UUID surveyId, UUID ticketId, UUID runId, List<UUID> revisionIds,
                            UUID actor) {
    public BusinessScope {
        revisionIds = revisionIds == null ? List.of() : List.copyOf(revisionIds);
    }

    /** In-process scope of a run: the authorized revisions come from the ticket's snapshot ({@code ticket_revision}). */
    public static BusinessScope forRun(JdbcClient jdbc, UUID merchant, UUID surveyId, UUID ticketId, UUID runId,
                                       UUID actor) {
        List<UUID> revisions = jdbc.sql("""
                SELECT revision_id FROM ticket_revision
                WHERE merchant_id = :m AND ticket_id = :t ORDER BY revision_id
                """).param("m", merchant).param("t", ticketId).query(UUID.class).list();
        return new BusinessScope(merchant, surveyId, ticketId, runId, revisions, actor);
    }
}
