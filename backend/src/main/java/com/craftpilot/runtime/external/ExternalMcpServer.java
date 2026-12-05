package com.craftpilot.runtime.external;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.runtime.tool.ToolBroker;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * MCP server for external workers (contract section 5): Streamable HTTP, JSON responses only, protocol 2025-06-18.
 *
 * <p>Every request, initialize included, is checked in this order: run token (401, {@code RUN_TOKEN_INVALID}), run
 * state (409, {@code LEASE_FENCE} / {@code RUN_CANCELLED} / {@code DEADLINE} / {@code RUN_NOT_ACTIVE}), then the
 * session, which is bound to (run, epoch, worker): a session from an earlier epoch is unknown (404) and the client
 * initializes again. Fencing and cancellation therefore never reach {@link ToolBroker}.
 *
 * <p>{@code tools/call} is accepted only for a call the model made in the run's latest RESPONSE_COMMITTED turn:
 * {@code _meta["craftpilot/callId"]} must be one of that turn's call ids, and the tool name and arguments must be the
 * ones the model sent (arguments compared as JSON values). The broker then runs the model's own argument string
 * with that turn's id and ordinal, so the {@code operation_key} is the one the Java loop would use and a repeated
 * call is answered from {@code tool_invocation} without running or counting again. Anything else is a JSON-RPC
 * error {@code -32602} with {@code data.code = TOOL_CALL_NOT_REQUESTED}. A broker refusal that is not a stop code
 * (tool budget, unknown tool, invalid arguments) fails the run with that code, as RunWorker does for the Java loop,
 * and is returned as {@code isError} with only the code.
 */
@Service
public class ExternalMcpServer {
    private static final Logger LOG = LoggerFactory.getLogger(ExternalMcpServer.class);
    public static final String PROTOCOL_VERSION = "2025-06-18";
    static final String CALL_ID_META = "craftpilot/callId";
    /** Errors that mean "stop": HTTP 409, JSON-RPC -32001. */
    private static final Set<String> STOP_CODES = Set.of("LEASE_FENCE", "RUN_CANCELLED", "DEADLINE", "RUN_NOT_ACTIVE");
    private static final Duration SESSION_TTL = Duration.ofHours(2);
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** HTTP status, JSON-RPC body (null for 202) and, for initialize, the new session id. */
    public record Response(int status, Object body, String sessionId) {}

    private record Session(UUID merchantId, UUID runId, long epoch, String workerId, Instant created) {
        boolean matches(RunTokenClaims claims) {
            return merchantId.equals(claims.merchantId()) && runId.equals(claims.runId())
                    && epoch == claims.leaseEpoch() && workerId.equals(claims.workerId());
        }
    }

    private record Bound(UUID turnId, int ordinal, String rawArguments) {}

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final RunTokenService tokens;
    private final ExternalRunService runs;
    private final ToolBroker broker;
    private final TransactionTemplate tx;

    public ExternalMcpServer(JdbcClient jdbc, ObjectMapper mapper, RunTokenService tokens, ExternalRunService runs,
                             ToolBroker broker, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.tokens = tokens;
        this.runs = runs;
        this.broker = broker;
        this.tx = tx;
    }

    public Response handle(String token, String sessionId, JsonNode request) {
        if (request == null || !request.isObject() || !"2.0".equals(request.path("jsonrpc").asText())) {
            return error(400, null, -32600, "Invalid JSON-RPC request", null);
        }
        JsonNode id = request.get("id");
        String method = request.path("method").asText(null);
        if (method == null) {
            // a client response to a server request; this server sends none
            return new Response(202, null, null);
        }

        RunTokenClaims claims;
        try {
            claims = tokens.verify(token);
            runs.requireActiveFailingDeadline(claims);
        } catch (ApiFailure ex) {
            return error(ex.status().value(), id, -32001, ex.getMessage(), ex.code());
        }

        if ("initialize".equals(method)) {
            return initialize(id, claims);
        }
        if (sessionId == null || sessionId.isBlank()) {
            return error(400, id, -32600, "Mcp-Session-Id header is required", "SESSION_REQUIRED");
        }
        Session session = sessions.get(sessionId);
        if (session == null || !session.matches(claims)) {
            if (session != null) {
                sessions.remove(sessionId); // from an earlier epoch: gone for good
            }
            return error(404, id, -32001, "Session not found; initialize again", "SESSION_NOT_FOUND");
        }
        if (id == null) {
            return new Response(202, null, null); // notification (e.g. notifications/initialized)
        }
        return switch (method) {
            case "ping" -> result(id, Map.of());
            case "tools/list" -> result(id, Map.of("tools", tools()));
            case "tools/call" -> callTool(id, claims, request.path("params"));
            default -> error(200, id, -32601, "Method not found", null);
        };
    }

    private Response initialize(JsonNode id, RunTokenClaims claims) {
        Instant now = Instant.now();
        sessions.entrySet().removeIf(e -> e.getValue().created().plus(SESSION_TTL).isBefore(now)
                || (e.getValue().runId().equals(claims.runId()) && e.getValue().epoch() != claims.leaseEpoch()));
        String sessionId = UUID.randomUUID().toString();
        sessions.put(sessionId, new Session(claims.merchantId(), claims.runId(), claims.leaseEpoch(),
                claims.workerId(), now));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", PROTOCOL_VERSION);
        result.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
        result.put("serverInfo", Map.of("name", "craftpilot", "version", "1"));
        LOG.info("external_mcp_session run={} worker={} epoch={}", claims.runId(), claims.workerId(),
                claims.leaseEpoch());
        Response ok = result(id, result);
        return new Response(ok.status(), ok.body(), sessionId);
    }

    /** The gateway's tool list (tool_release), in MCP form. */
    private List<Map<String, Object>> tools() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> tool : broker.toolSchemas()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> fn = (Map<String, Object>) tool.get("function");
            Map<String, Object> mcp = new LinkedHashMap<>();
            mcp.put("name", fn.get("name"));
            mcp.put("description", fn.get("description"));
            mcp.put("inputSchema", fn.get("parameters"));
            out.add(mcp);
        }
        return out;
    }

    private Response callTool(JsonNode id, RunTokenClaims claims, JsonNode params) {
        String name = params.path("name").asText(null);
        JsonNode arguments = params.has("arguments") ? params.get("arguments") : NODES.objectNode();
        String callId = params.path("_meta").path(CALL_ID_META).asText(null);
        Bound bound = bind(claims, callId, name, arguments);
        if (bound == null) {
            LOG.info("external_mcp_call_not_requested run={} epoch={} tool={}", claims.runId(), claims.leaseEpoch(),
                    name);
            return error(200, id, -32602, "Tool call was not made by the model in the latest committed turn",
                    "TOOL_CALL_NOT_REQUESTED");
        }
        Map<String, Object> result;
        try {
            result = broker.dispatch(runs.actor(claims), claims.merchantId(), claims.surveyId(), claims.runId(),
                    claims.taskId(), bound.turnId(), claims.leaseEpoch(), bound.ordinal(), name,
                    bound.rawArguments(), callId);
        } catch (ApiFailure ex) {
            if (STOP_CODES.contains(ex.code())) {
                return error(409, id, -32001, ex.getMessage(), ex.code());
            }
            // In the Java loop a broker refusal (tool budget, unknown tool, arguments failing the schema) leaves
            // executeResearch and RunWorker fails the run with that code; the external path ends the run the same
            // way, so both paths fail the same runs. The worker sees isError now and 409 on its next call.
            tx.executeWithoutResult(status -> runs.failRun(claims.merchantId(), claims.surveyId(), claims.runId(),
                    claims.ticketId(), claims.leaseEpoch(), ex.code()));
            LOG.info("external_mcp_tool_refused run={} tool={} code={}", claims.runId(), name, ex.code());
            Map<String, Object> code = Map.of("code", ex.code());
            return result(id, toolResult(code, true));
        }
        return result(id, toolResult(result, Boolean.FALSE.equals(result.get("ok"))));
    }

    /**
     * The model's call {@code callId} in the run's latest committed turn, if {@code name} and {@code arguments}
     * are the ones the model sent; otherwise null.
     */
    private Bound bind(RunTokenClaims claims, String callId, String name, JsonNode arguments) {
        if (callId == null || name == null) {
            return null;
        }
        var latest = jdbc.sql("""
                SELECT id, tool_batch_json::text AS tools FROM agent_turn
                WHERE merchant_id = :m AND run_id = :run AND status = 'RESPONSE_COMMITTED'
                ORDER BY turn_no DESC LIMIT 1
                """).param("m", claims.merchantId()).param("run", claims.runId())
                .query((rs, i) -> Map.entry(rs.getObject("id", UUID.class),
                        rs.getString("tools") == null ? "[]" : rs.getString("tools")))
                .optional().orElse(null);
        if (latest == null) {
            return null;
        }
        for (JsonNode call : mapper.readTree(latest.getValue())) {
            if (!callId.equals(call.path("id").asText()) || !name.equals(call.path("name").asText())) {
                continue;
            }
            String raw = call.path("arguments").asText("{}");
            JsonNode modelArguments;
            try {
                modelArguments = mapper.readTree(raw);
            } catch (RuntimeException ex) {
                // the model sent arguments that are not JSON: no worker can repeat them, so the call is bound by
                // id and name alone and the broker gets the model's string (and refuses it, as in the Java loop)
                return new Bound(latest.getKey(), call.path("ordinal").asInt(), raw);
            }
            return modelArguments.equals(arguments)
                    ? new Bound(latest.getKey(), call.path("ordinal").asInt(), raw) : null;
        }
        return null;
    }

    private Map<String, Object> toolResult(Map<String, Object> structured, boolean isError) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("content", List.of(Map.of("type", "text", "text", mapper.writeValueAsString(structured))));
        out.put("structuredContent", structured);
        out.put("isError", isError);
        return out;
    }

    private static Response result(JsonNode id, Object result) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("id", id);
        body.put("result", result);
        return new Response(200, body, null);
    }

    private static Response error(int status, JsonNode id, int code, String message, String appCode) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        if (appCode != null) {
            error.put("data", Map.of("code", appCode));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("id", id);
        body.put("error", error);
        return new Response(status, body, null);
    }
}
