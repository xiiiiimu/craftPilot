package com.craftpilot.runtime;

import com.craftpilot.runtime.external.InternalProperties;
import com.craftpilot.runtime.platform.AgentPlatformProperties;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * U4-6: which research workflow a ticket gets when {@code workflowId} is omitted.
 * Default is {@code agent-platform}; set {@code craftpilot.runtime.default-research-workflow=launch-research-r3}
 * to keep the Java {@code AgentLoop}. When the default is the platform, the management port and
 * {@code craftpilot.agent-platform.secret} must be configured or the process refuses to start (no silent Java fallback).
 */
@Component
public class ResearchWorkflowDefaults {
    public static final String JAVA_RESEARCH = "launch-research-r3";
    public static final String PLATFORM = AgentPlatformProperties.WORKFLOW;

    private static final Set<String> ALLOWED = Set.of(JAVA_RESEARCH, PLATFORM);

    private final String defaultWorkflow;

    public ResearchWorkflowDefaults(
            @Value("${craftpilot.runtime.default-research-workflow:agent-platform}") String defaultWorkflow,
            AgentPlatformProperties platform,
            InternalProperties internal) {
        String chosen = defaultWorkflow == null ? "" : defaultWorkflow.strip();
        if (!ALLOWED.contains(chosen)) {
            throw new IllegalStateException(
                    "craftpilot.runtime.default-research-workflow must be 'agent-platform' or 'launch-research-r3', got '"
                            + chosen + "'");
        }
        if (PLATFORM.equals(chosen) && (!platform.configured() || !internal.enabled())) {
            throw new IllegalStateException(
                    "default research workflow is agent-platform but the platform path is not ready "
                            + "(need craftpilot.internal.enabled=true, craftpilot.internal secrets, and "
                            + "craftpilot.agent-platform.secret). Set CRAFTPILOT_RUNTIME_DEFAULT_RESEARCH_WORKFLOW="
                            + JAVA_RESEARCH + " to use the Java AgentLoop, or finish the platform configuration. "
                            + "Refusing to start rather than falling back to Java.");
        }
        this.defaultWorkflow = chosen;
    }

    public String defaultWorkflow() {
        return defaultWorkflow;
    }

    public boolean platformDefault() {
        return PLATFORM.equals(defaultWorkflow);
    }
}
