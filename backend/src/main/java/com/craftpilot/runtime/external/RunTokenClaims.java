package com.craftpilot.runtime.external;

import java.util.List;
import java.util.UUID;

/**
 * What a run token binds a call to (contract 2.3): one run of one merchant, one lease epoch, one worker.
 * {@code exp} is epoch milliseconds and equals the lease_until the token was issued with. {@code revisionIds} is the
 * ticket's authorized revision list (U3 contract 3.2); business calls are limited to it.
 */
public record RunTokenClaims(UUID merchantId, UUID runId, UUID surveyId, UUID ticketId, UUID taskId,
                             long leaseEpoch, String workerId, long exp, List<UUID> revisionIds) {
    public RunTokenClaims {
        revisionIds = revisionIds == null ? List.of() : List.copyOf(revisionIds);
    }
}
