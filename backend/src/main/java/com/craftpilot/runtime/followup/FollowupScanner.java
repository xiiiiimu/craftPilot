package com.craftpilot.runtime.followup;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class FollowupScanner {
    private final FollowupService followups;

    public FollowupScanner(FollowupService followups) {
        this.followups = followups;
    }

    /** Resume follow-ups whose wait has expired. Due rows are locked with SKIP LOCKED. */
    @Scheduled(fixedDelayString = "${craftpilot.runtime.followup-scan-interval-ms:2000}")
    public void scan() {
        followups.scanDue();
    }
}
