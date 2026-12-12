package com.craftpilot.runtime.followup;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class FollowupScanner {
    private static final Logger LOG = LoggerFactory.getLogger(FollowupScanner.class);

    private final FollowupService followups;

    public FollowupScanner(FollowupService followups) {
        this.followups = followups;
    }

    /**
     * Resume follow-ups whose wait has expired. Due rows are locked with SKIP LOCKED.
     * No-op while the feature switch is off, so default-off test contexts do not keep polling.
     */
    @Scheduled(fixedDelayString = "${craftpilot.runtime.followup-scan-interval-ms:2000}")
    public void scan() {
        if (!followups.enabled()) {
            return;
        }
        try {
            followups.scanDue();
        } catch (RuntimeException ex) {
            // Suite teardown can stop Testcontainers while a previous context's scheduler still fires.
            LOG.debug("followup_scan_skipped type={} msg={}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }
}
