package com.craftpilot.runtime.trigger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Retries {@code SURVEY_CLOSING} triggers that deferred because the agent platform was unreachable,
 * until {@code closing_deadline_at}. Past the deadline the scanner records {@code SURVEY_WINDOW_CLOSED}.
 */
@Component
public class ClosingTriggerScanner {
    private static final Logger LOG = LoggerFactory.getLogger(ClosingTriggerScanner.class);

    private final TriggerService triggers;
    private final int batchSize;

    public ClosingTriggerScanner(TriggerService triggers,
                                 @Value("${craftpilot.runtime.closing-trigger-scan-batch:20}") int batchSize) {
        this.triggers = triggers;
        this.batchSize = Math.max(1, batchSize);
    }

    @Scheduled(fixedDelayString = "${craftpilot.runtime.closing-trigger-scan-interval-ms:3000}")
    public void scan() {
        try {
            triggers.scanDeferredClosingTriggers(batchSize);
        } catch (RuntimeException ex) {
            LOG.debug("closing_trigger_scan_skipped type={} msg={}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }
}
