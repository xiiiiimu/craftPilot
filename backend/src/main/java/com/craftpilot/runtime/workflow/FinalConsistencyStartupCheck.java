package com.craftpilot.runtime.workflow;

import com.craftpilot.runtime.release.AgentSpecResolver;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Refuses to start with {@code craftpilot.runtime.final-consistency-check} on when the research prompt the runs
 * would use (the pinned {@code craftpilot.runtime.research-prompt-version}, else the latest) does not output
 * {@code pollReadings} and {@code concerns}. Without those fields {@link FinalConsistencyCheck} treats the readings
 * as empty, so every answer of a run that saw a poll would be retried once and then fail with INCONSISTENT_FINAL.
 * Runs immediately after all singletons are created (Flyway has migrated by then); throwing fails the startup.
 */
@Component
public class FinalConsistencyStartupCheck implements SmartInitializingSingleton {
    private final AgentSpecResolver specs;
    private final boolean enabled;

    public FinalConsistencyStartupCheck(AgentSpecResolver specs,
                                        @Value("${craftpilot.runtime.final-consistency-check:false}") boolean enabled) {
        this.specs = specs;
        this.enabled = enabled;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (!enabled) {
            return;
        }
        AgentSpecResolver.ResolvedSpec spec = specs.research();
        if (!specs.supportsFinalFields(spec)) {
            throw new IllegalStateException("craftpilot.runtime.final-consistency-check=true needs a research prompt "
                    + "that outputs pollReadings and concerns, but " + spec.id() + " version " + spec.version()
                    + " does not. Pin one that does with craftpilot.runtime.research-prompt-version (4, 4.1 or 4.2) "
                    + "or turn the check off.");
        }
    }
}
