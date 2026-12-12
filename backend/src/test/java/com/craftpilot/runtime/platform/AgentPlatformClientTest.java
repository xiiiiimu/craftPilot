package com.craftpilot.runtime.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.craftpilot.common.ApiFailure;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** U4-3: the business -> platform client against a local HTTP server. */
class AgentPlatformClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SECRET = "agent-api-secret-" + UUID.randomUUID();

    private HttpServer server;
    private final List<String[]> seen = new ArrayList<>(); // path, authorization, body, query
    private int status = 201;
    private String reply = "";

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            seen.add(new String[] {exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                    exchange.getRequestURI().getRawQuery()});
            byte[] body = reply.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private AgentPlatformClient client(boolean enabled, String secret) {
        return new AgentPlatformClient(new AgentPlatformProperties(enabled,
                "http://127.0.0.1:" + server.getAddress().getPort() + "/", secret), JSON);
    }

    private static AgentPlatformClient.CreateRequest request(UUID ticket, UUID run) {
        return new AgentPlatformClient.CreateRequest(UUID.randomUUID(), UUID.randomUUID(), ticket, run, "Decide",
                List.of(UUID.randomUUID()), UUID.randomUUID(), Instant.parse("2026-12-12T10:00:00Z"), "manual-create",
                "ticket:" + ticket + ":attempt:1");
    }

    @Test
    void createSendsTheSnapshotWithTheServiceCredential() {
        UUID ticket = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        reply = "{\"ticketId\":\"" + ticket + "\",\"runId\":\"" + run + "\",\"status\":\"QUEUED\",\"created\":true}";
        var request = request(ticket, run);

        var created = client(true, SECRET).create(request);

        assertThat(created).isEqualTo(new AgentPlatformClient.Created(ticket, run, "QUEUED", true));
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0)[0]).isEqualTo("/v1/research:create");
        assertThat(seen.get(0)[1]).isEqualTo("Bearer " + SECRET);
        JsonNode body = JSON.readTree(seen.get(0)[2]);
        assertThat(body.path("workflowId").asString()).isEqualTo("agent-platform");
        assertThat(body.path("ticketId").asString()).isEqualTo(ticket.toString());
        assertThat(body.path("runId").asString()).isEqualTo(run.toString());
        assertThat(body.path("merchantId").asString()).isEqualTo(request.merchantId().toString());
        assertThat(body.path("createdBy").asString()).isEqualTo(request.createdBy().toString());
        assertThat(body.path("revisionIds").get(0).asString()).isEqualTo(request.revisionIds().get(0).toString());
        assertThat(body.path("deadlineAt").asString()).isEqualTo("2026-12-12T10:00:00Z");
        assertThat(body.path("idempotencyKey").asString()).isEqualTo(request.idempotencyKey());
    }

    @Test
    void cancelReturnsThePlatformStatus() {
        status = 200;
        reply = "{\"runId\":\"" + UUID.randomUUID() + "\",\"status\":\"CANCEL_REQUESTED\",\"version\":3}";
        UUID ticket = UUID.randomUUID();
        assertThat(client(true, SECRET).cancel(UUID.randomUUID(), ticket, "stop", "ticket-cancel:" + ticket))
                .isEqualTo("CANCEL_REQUESTED");
        assertThat(seen.get(0)[0]).isEqualTo("/v1/research:cancel");
        assertThat(JSON.readTree(seen.get(0)[2]).path("ticketId").asString()).isEqualTo(ticket.toString());
    }

    @Test
    void eventsReadThePlatformFeedAfterASequence() {
        status = 200;
        reply = """
                {"runId":"r","status":"RUNNING","events":[
                 {"seq":3,"eventType":"TOOL_CALL","payload":{"tool":"survey_get_stats","ordinal":0},"createdAt":"x"},
                 {"seq":4,"eventType":"TOOL_RESULT","payload":{},"createdAt":"y"}]}""";
        UUID merchant = UUID.randomUUID();
        UUID run = UUID.randomUUID();

        var events = client(true, SECRET).events(merchant, run, 2);

        assertThat(events.status()).isEqualTo("RUNNING");
        assertThat(events.events()).containsExactly(
                new AgentPlatformClient.Event(3, "TOOL_CALL", "{\"tool\":\"survey_get_stats\",\"ordinal\":0}"),
                new AgentPlatformClient.Event(4, "TOOL_RESULT", "{}"));
        assertThat(seen.get(0)[0]).isEqualTo("/v1/runs/" + run + "/events");
        assertThat(seen.get(0)[3]).isEqualTo("merchantId=" + merchant + "&afterSeq=2");
        assertThat(seen.get(0)[1]).isEqualTo("Bearer " + SECRET);
    }

    @Test
    void failuresAreApiFailuresWithoutThePlatformBody() {
        status = 503;
        reply = "{\"code\":\"INTERNAL\",\"message\":\"secret detail\"}";
        assertThatThrownBy(() -> client(true, SECRET).create(request(UUID.randomUUID(), UUID.randomUUID())))
                .isInstanceOfSatisfying(ApiFailure.class, ex -> {
                    assertThat(ex.code()).isEqualTo("AGENT_PLATFORM_UNAVAILABLE");
                    assertThat(ex.getMessage()).doesNotContain("secret detail");
                });
        status = 400;
        reply = "{\"code\":\"WORKFLOW_DISABLED\"}";
        assertThatThrownBy(() -> client(true, SECRET).create(request(UUID.randomUUID(), UUID.randomUUID())))
                .isInstanceOfSatisfying(ApiFailure.class,
                        ex -> assertThat(ex.code()).isEqualTo("AGENT_PLATFORM_REJECTED"));
        server.stop(0);
        assertThatThrownBy(() -> client(true, SECRET).create(request(UUID.randomUUID(), UUID.randomUUID())))
                .isInstanceOfSatisfying(ApiFailure.class,
                        ex -> assertThat(ex.code()).isEqualTo("AGENT_PLATFORM_UNAVAILABLE"));
    }

    @Test
    void anUnconfiguredPlatformIsNeverCalled() {
        for (AgentPlatformClient unconfigured : List.of(client(false, SECRET), client(true, ""))) {
            assertThatThrownBy(() -> unconfigured.create(request(UUID.randomUUID(), UUID.randomUUID())))
                    .isInstanceOfSatisfying(ApiFailure.class,
                            ex -> assertThat(ex.code()).isEqualTo("WORKFLOW_DISABLED"));
        }
        assertThat(seen).isEmpty();
    }
}
