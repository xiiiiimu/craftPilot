package com.craftpilot.runtime.platform;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * {@code craftpilot.agent-platform.*} (U4-3): where the Python agent platform listens and the service credential
 * the business side presents to it ({@code CRAFTPILOT_AGENT_API_SECRET} on the platform). Tickets may use workflow
 * {@code agent-platform} only when this is enabled, the secret is set and the management port
 * ({@code craftpilot.internal.*}) is on, since the platform reaches the business side through it. The default
 * research workflow is {@code agent-platform} (U4-6); set {@code craftpilot.runtime.default-research-workflow}
 * to {@code launch-research-r3} to keep the Java loop.
 */
@Component
public class AgentPlatformProperties {
    public static final String WORKFLOW = "agent-platform";

    private final boolean enabled;
    private final String baseUrl;
    private final String secret;

    public AgentPlatformProperties(@Value("${craftpilot.agent-platform.enabled:true}") boolean enabled,
                                   @Value("${craftpilot.agent-platform.base-url:http://127.0.0.1:18082}") String baseUrl,
                                   @Value("${craftpilot.agent-platform.secret:}") String secret) {
        this.enabled = enabled;
        String url = baseUrl == null ? "" : baseUrl.strip();
        this.baseUrl = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        this.secret = secret == null ? "" : secret.strip();
    }

    public boolean enabled() {
        return enabled;
    }

    /** Enabled and given a credential; the business side never calls the platform otherwise. */
    public boolean configured() {
        return enabled && !secret.isEmpty() && !baseUrl.isEmpty();
    }

    public String baseUrl() {
        return baseUrl;
    }

    String secret() {
        return secret;
    }
}
