package com.craftpilot.runtime.external;

import java.util.UUID;

/**
 * What a run token binds a call to (contract 2.3): one run of one merchant, one lease epoch, one worker.
 * {@code exp} is epoch milliseconds and equals the lease_until the token was issued with.
 */
public record RunTokenClaims(UUID merchantId, UUID runId, UUID surveyId, UUID ticketId, UUID taskId,
                             long leaseEpoch, String workerId, long exp) {}
