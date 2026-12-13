package com.craftpilot.runtime.external;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.runtime.platform.AgentPlatformTerminalService;
import com.craftpilot.runtime.release.AgentSpecResolver;
import com.craftpilot.runtime.tool.ToolBroker;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * U4: what the agent platform needs from the business side outside a run token, on the management port behind the
 * service credential ({@link InternalEndpointFilter}): the research instructions as {@link AgentSpecResolver}
 * resolves them (the platform checks the content hash at startup), and the terminal state of a platform run.
 */
@RestController
public class InternalAgentPlatformController {
    public record TerminalRequest(UUID merchantId, String status, String terminalReason,
                                  Map<String, Object> finalOutput) {}

    private final AgentSpecResolver specs;
    private final AgentPlatformTerminalService terminals;
    private final ToolBroker tools;

    public InternalAgentPlatformController(AgentSpecResolver specs, AgentPlatformTerminalService terminals,
                                            ToolBroker tools) {
        this.specs = specs;
        this.terminals = terminals;
        this.tools = tools;
    }

    @GetMapping("/internal/v1/tool-release")
    Map<String, Object> researchToolRelease() {
        List<Map<String, Object>> openAi = tools.researchOpenAiToolSchemas();
        List<Map<String, Object>> entries = new ArrayList<>();
        for (ToolBroker.ToolReleaseRow row : tools.enabledToolRows(ToolBroker.researchToolNames())) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("toolName", row.toolName());
            item.put("version", row.version());
            item.put("effectClass", row.effectClass());
            item.put("inputSchema", row.inputSchema());
            item.put("contentHash", row.contentHash());
            entries.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("contentHash", tools.openAiToolSchemasHash(openAi));
        out.put("tools", entries);
        return out;
    }

    @GetMapping("/internal/v1/agent-specs/research")
    Map<String, Object> researchSpec() {
        AgentSpecResolver.ResolvedSpec spec = specs.research();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("specId", spec.id());
        out.put("version", spec.version());
        out.put("contentHash", spec.contentHash());
        out.put("instructions", spec.instructions());
        return out;
    }

    @PostMapping("/internal/v1/runs/{runId}:terminal")
    Map<String, Object> terminal(@PathVariable UUID runId, @RequestBody TerminalRequest request) {
        if (request == null || request.merchantId() == null) {
            throw ApiFailure.invalid("Missing merchantId");
        }
        return terminals.apply(request.merchantId(), runId, request.status(), request.terminalReason(),
                request.finalOutput());
    }
}
