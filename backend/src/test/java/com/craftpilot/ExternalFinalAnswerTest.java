package com.craftpilot;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.ExternalWorkerFixture.Reply;
import com.craftpilot.runtime.external.InternalServer;
import com.sun.net.httpserver.HttpServer;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

/**
 * S1-5 (contract 3.4 and 6): the final answer is submitted by turn id only and judged by the same
 * {@code FinalAnswerValidator} as the Java loop, on the full reply the gateway stored; the transcript lets a new
 * worker rebuild its state from committed turns.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class ExternalFinalAnswerTest {
    static final String LG = "launch-research-lg";
    static final String SECRET = "worker-secret-" + UUID.randomUUID() + UUID.randomUUID();
    static final String TOKEN_KEY = "run-token-key-" + UUID.randomUUID() + UUID.randomUUID();
    static final String CHAT_PATH = "/internal/llm/v1/chat/completions";
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-external-final";

    /** Assistant content of the next chat reply; null makes the stub answer with two tool calls instead. */
    static final AtomicReference<String> NEXT_CONTENT = new AtomicReference<>();
    private static HttpServer openaiStub;
    private static HttpServer chatStub;

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg16-trixie@sha256:9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a")
                    .asCompatibleSubstituteFor("postgres"));
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(
            "redis:7.4.12-alpine3.22@sha256:7f7d30b7fdd09467bac58198a1f166dd69789d348d4fe859cccb20e0cf287fbe")
            .withExposedPorts(6379);
    @Container
    static final GenericContainer<?> MINIO = new GenericContainer<>(
            "cgr.dev/chainguard/minio@sha256:786cb11d340b1a657de8dc899560e36e1d1fb371d3d6f3eb6c903a0bb0cec714")
            .withEnv("MINIO_ROOT_USER", MINIO_USER).withEnv("MINIO_ROOT_PASSWORD", MINIO_PASSWORD)
            .withCommand("server", "/data").withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/minio/health/ready").forStatusCode(200));

    @DynamicPropertySource
    static void configuration(DynamicPropertyRegistry config) throws IOException {
        openaiStub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        openaiStub.createContext("/v1/embeddings", exchange -> {
            exchange.getRequestBody().readAllBytes();
            StringBuilder vector = new StringBuilder("[");
            for (int i = 0; i < 1536; i++) {
                vector.append(i == 0 ? "" : ",").append(0.5f);
            }
            byte[] body = ("{\"data\":[{\"embedding\":" + vector + "]}],\"usage\":{\"total_tokens\":8}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        openaiStub.start();
        chatStub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        chatStub.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String content = NEXT_CONTENT.get();
            String body;
            if (content == null) {
                String args = ExternalWorkerFixture.JSON.writeValueAsString(
                        "{\"revisionId\":\"" + fixture.revision + "\"}");
                body = """
                        {"id":"c","choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant",
                        "content":null,"tool_calls":[
                        {"id":"call_stats","type":"function","function":{"name":"survey_get_stats","arguments":%s}},
                        {"id":"call_sample","type":"function","function":{"name":"sample_get_snapshot","arguments":%s}}
                        ]}}],"usage":{"prompt_tokens":100,"completion_tokens":20}}
                        """.formatted(args, args);
            } else {
                body = """
                        {"id":"c","choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant",
                        "content":%s}}],"usage":{"prompt_tokens":100,"completion_tokens":20}}
                        """.formatted(ExternalWorkerFixture.JSON.writeValueAsString(content));
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("x-request-id", "req_final_" + UUID.randomUUID());
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        chatStub.start();

        config.add("CRAFTPILOT_JDBC_URL", ExternalFinalAnswerTest::jdbcUrl);
        config.add("CRAFTPILOT_POSTGRES_USER", POSTGRES::getUsername);
        config.add("CRAFTPILOT_POSTGRES_PASSWORD", POSTGRES::getPassword);
        config.add("CRAFTPILOT_REDIS_HOST", REDIS::getHost);
        config.add("CRAFTPILOT_REDIS_PORT", () -> REDIS.getMappedPort(6379).toString());
        config.add("CRAFTPILOT_MINIO_ENDPOINT", () -> "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000));
        config.add("CRAFTPILOT_MINIO_ACCESS_KEY", () -> MINIO_USER);
        config.add("CRAFTPILOT_MINIO_SECRET_KEY", () -> MINIO_PASSWORD);
        config.add("CRAFTPILOT_MINIO_BUCKET", () -> BUCKET);
        config.add("craftpilot.auth.dev-enabled", () -> "true");
        config.add("craftpilot.openai.base-url", () -> "http://127.0.0.1:" + openaiStub.getAddress().getPort());
        config.add("craftpilot.openai.api-key", () -> "test-key");
        config.add("craftpilot.chat.base-url", () -> "http://127.0.0.1:" + chatStub.getAddress().getPort());
        config.add("craftpilot.chat.api-key", () -> "test-chat-key");
        config.add("craftpilot.outbox.dispatch-enabled", () -> "false");
        config.add("craftpilot.runtime.worker-enabled", () -> "false");
        config.add("craftpilot.runtime.final-consistency-check", () -> "true");
        config.add("craftpilot.runtime.research-prompt-version", () -> "4.2");
        config.add("craftpilot.internal.enabled", () -> "true");
        config.add("craftpilot.internal.port", () -> "0");
        config.add("craftpilot.internal.worker-secret", () -> SECRET);
        config.add("craftpilot.internal.run-token-key", () -> TOKEN_KEY);
    }

    @AfterAll
    static void stopStubs() {
        chatStub.stop(0);
        openaiStub.stop(0);
    }

    @Autowired JdbcClient jdbc;
    @Autowired InternalServer internalServer;

    static ExternalWorkerFixture fixture;
    static UUID evidence;

    @BeforeAll
    static void fixtures(@Autowired JdbcClient jdbc, @Autowired PasswordEncoder encoder,
                         @Autowired MinioClient minio, @Autowired TestRestTemplate rest) throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        fixture = ExternalWorkerFixture.create(jdbc, encoder, rest);
        evidence = fixture.evidence(jdbc, encoder, "面料很软，会买");
    }

    @BeforeEach
    void reset() {
        jdbc.sql("""
                UPDATE agent_run SET status = 'CANCELLED', updated_at = clock_timestamp()
                WHERE merchant_id = :m AND status IN ('QUEUED','RUNNING','RECOVERING','CANCEL_REQUESTED')
                """).param("m", fixture.merchant).update();
        NEXT_CONTENT.set(null);
    }

    // ------------------------------------------------------------------ accepted

    @Test
    void finalTurnIsAcceptedFromTheFullStoredReplyAndJavaWritesTheTerminalState() {
        Worker w = claimNew("lg-a");
        // longer than response_summary keeps (900 characters): only the full reply parses
        NEXT_CONTENT.set(answer("PRODUCE", "x".repeat(1500), List.of(evidence), false));
        UUID turn = modelTurn(w, "k1");

        Reply reply = submitFinal(w, Map.of("turnId", turn,
                "content", answer("HOLD", "forged", List.of(), false), "merchantId", UUID.randomUUID()));

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body().path("outcome").asText()).isEqualTo("SUCCEEDED");
        assertThat(reply.body().path("finalOutput").path("recommendation").asText())
                .as("the worker cannot rewrite the answer").isEqualTo("PRODUCE");
        assertThat(reply.body().path("finalOutput").path("evidenceIds").get(0).asText())
                .isEqualTo(evidence.toString());
        assertThat(runStatus(w.run())).isEqualTo("SUCCEEDED");
        assertThat(ticketStatus(w.run())).isEqualTo("COMPLETED");
        assertThat(ExternalWorkerFixture.JSON.readTree(jdbc.sql("""
                SELECT final_output_json::text FROM agent_run WHERE merchant_id = :m AND id = :id
                """).param("m", fixture.merchant).param("id", w.run()).query(String.class).single())
                .path("recommendation").asText()).isEqualTo("PRODUCE");
        assertThat(taskStatus(w.run())).isEqualTo("SUCCEEDED");
    }

    @Test
    void resubmittingTheSameTurnReturnsTheFirstResult() {
        Worker w = claimNew("lg-a");
        NEXT_CONTENT.set(answer("TRIAL", "s", List.of(evidence), false));
        UUID turn = modelTurn(w, "k1");
        Reply first = submitFinal(w, Map.of("turnId", turn));

        Reply second = submitFinal(w, Map.of("turnId", turn));

        assertThat(second.status()).isEqualTo(200);
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(events(w.run(), "RUN_FAILED")).isZero();
    }

    // ------------------------------------------------------------------ rejected: same reasons as the Java loop

    @Test
    void theValidatorStagesFailTheRunWithTheJavaLoopReasons() {
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("not a json answer", "FINAL_PARSE_FAILED");
        cases.put(answer("MAYBE", "s", List.of(evidence), false), "INVALID_RECOMMENDATION");
        cases.put(answer("PRODUCE", "s", List.of(UUID.randomUUID()), false), "EVIDENCE_VALIDATION_FAILED");
        cases.put(answer("PRODUCE", "s", List.of(), false), "EVIDENCE_VALIDATION_FAILED");
        for (Map.Entry<String, String> c : cases.entrySet()) {
            Worker w = claimNew("lg-a");
            NEXT_CONTENT.set(c.getKey());
            UUID turn = modelTurn(w, "k1");

            Reply reply = submitFinal(w, Map.of("turnId", turn));

            assertThat(reply.status()).isEqualTo(200);
            assertThat(reply.body().path("outcome").asText()).isEqualTo("FAILED");
            assertThat(reply.body().path("reason").asText()).isEqualTo(c.getValue());
            assertThat(runStatus(w.run())).isEqualTo("FAILED");
            assertThat(terminalReason(w.run())).isEqualTo(c.getValue());
            assertThat(ticketStatus(w.run())).isEqualTo("FAILED");
        }
    }

    @Test
    void firstInconsistentAnswerGetsOneCorrectionTheSecondFailsTheRun() {
        Worker w = claimNew("lg-a");
        NEXT_CONTENT.set(answer("PRODUCE", "s", List.of(evidence), true));
        UUID first = modelTurn(w, "k1");

        Reply retry = submitFinal(w, Map.of("turnId", first));
        assertThat(retry.status()).isEqualTo(200);
        assertThat(retry.body().path("outcome").asText()).isEqualTo("RETRY");
        assertThat(retry.body().path("correction").asText()).contains("consistency check");
        assertThat(runStatus(w.run())).isEqualTo("RUNNING");
        assertThat(submitFinal(w, Map.of("turnId", first)).body()).as("idempotent").isEqualTo(retry.body());
        assertThat(events(w.run(), "FINAL_CONSISTENCY_RETRY")).isEqualTo(1);

        UUID second = modelTurn(w, "k2");
        Reply failed = submitFinal(w, Map.of("turnId", second));

        assertThat(failed.body().path("outcome").asText()).isEqualTo("FAILED");
        assertThat(failed.body().path("reason").asText()).isEqualTo("INCONSISTENT_FINAL");
        assertThat(terminalReason(w.run())).isEqualTo("INCONSISTENT_FINAL");
    }

    @Test
    void correctedAnswerAfterTheRetryIsAccepted() {
        Worker w = claimNew("lg-a");
        NEXT_CONTENT.set(answer("PRODUCE", "s", List.of(evidence), true));
        UUID first = modelTurn(w, "k1");
        assertThat(submitFinal(w, Map.of("turnId", first)).body().path("outcome").asText()).isEqualTo("RETRY");

        NEXT_CONTENT.set(answer("REVISE", "s", List.of(evidence), false));
        UUID second = modelTurn(w, "k2");
        Reply accepted = submitFinal(w, Map.of("turnId", second));

        assertThat(accepted.body().path("outcome").asText()).isEqualTo("SUCCEEDED");
        assertThat(runStatus(w.run())).isEqualTo("SUCCEEDED");
    }

    // ------------------------------------------------------------------ which turn may be final

    @Test
    void onlyTheLatestCommittedTurnWithoutToolCallsCanBeFinal() {
        Worker w = claimNew("lg-a");
        UUID toolTurn = modelTurn(w, "k1"); // tool calls
        assertNotAFinalTurn(submitFinal(w, Map.of("turnId", toolTurn)));

        NEXT_CONTENT.set(answer("PRODUCE", "s", List.of(evidence), false));
        UUID older = modelTurn(w, "k2");
        modelTurn(w, "k3");
        assertNotAFinalTurn(submitFinal(w, Map.of("turnId", older)));
        assertNotAFinalTurn(submitFinal(w, Map.of("turnId", UUID.randomUUID())));
        assertThat(submitFinal(w, Map.of()).status()).isEqualTo(422);
        assertThat(runStatus(w.run())).isEqualTo("RUNNING");
    }

    @Test
    void submissionsAfterTheLeaseWasLostAreFenced() {
        Worker a = claimNew("lg-a");
        NEXT_CONTENT.set(answer("PRODUCE", "s", List.of(evidence), false));
        UUID turn = modelTurn(a, "k1");
        expireLease(a.run());
        assertThat(claim("lg-b").status()).isEqualTo(200);

        Reply fenced = submitFinal(a, Map.of("turnId", turn));

        assertThat(fenced.status()).isEqualTo(409);
        assertThat(fenced.code()).isEqualTo("LEASE_FENCE");
        assertThat(runStatus(a.run())).isEqualTo("RECOVERING");

        Worker c = claimNew("lg-c");
        NEXT_CONTENT.set(answer("PRODUCE", "s", List.of(evidence), false));
        UUID cancelledTurn = modelTurn(c, "k1");
        fixture.cancelRun(c.run());
        Reply cancelled = submitFinal(c, Map.of("turnId", cancelledTurn));
        assertThat(cancelled.status()).isEqualTo(409);
        assertThat(cancelled.code()).isEqualTo("RUN_CANCELLED");
    }

    // ------------------------------------------------------------------ transcript

    @Test
    void transcriptListsCommittedTurnsWithToolResultsAndFeedback() {
        Worker w = claimNew("lg-a");
        UUID toolTurn = modelTurn(w, "k1");
        String session = mcpInitialize(w);
        Reply tool = mcpCall(w, session, "survey_get_stats", "call_stats");
        assertThat(tool.body().path("result").path("isError").asBoolean()).isFalse();
        NEXT_CONTENT.set(answer("PRODUCE", "s", List.of(evidence), true));
        UUID finalTurn = modelTurn(w, "k2");
        assertThat(submitFinal(w, Map.of("turnId", finalTurn)).body().path("outcome").asText()).isEqualTo("RETRY");
        UUID abandoned = modelTurn(w, "k3");
        jdbc.sql("UPDATE agent_turn SET status = 'ABANDONED' WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", abandoned).update();

        Reply reply = transcript(w);

        assertThat(reply.status()).isEqualTo(200);
        JsonNode turns = reply.body().path("turns");
        assertThat(turns.size()).as("ABANDONED turns are left out").isEqualTo(2);
        JsonNode first = turns.get(0);
        assertThat(first.path("turnNo").asInt()).isEqualTo(1);
        assertThat(first.path("turnId").asText()).isEqualTo(toolTurn.toString());
        assertThat(first.path("assistant").path("toolCalls").size()).isEqualTo(2);
        assertThat(first.path("assistant").path("toolCalls").get(0).path("id").asText()).isEqualTo("call_stats");
        assertThat(first.path("toolResults").size()).as("call_sample was never executed").isEqualTo(1);
        assertThat(first.path("toolResults").get(0).path("callId").asText()).isEqualTo("call_stats");
        assertThat(first.path("toolResults").get(0).path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(first.path("toolResults").get(0).path("result"))
                .isEqualTo(tool.body().path("result").path("structuredContent"));
        assertThat(first.path("consistencyFeedback").isNull()).isTrue();
        JsonNode second = turns.get(1);
        assertThat(second.path("turnId").asText()).isEqualTo(finalTurn.toString());
        assertThat(second.path("assistant").path("content").asText()).contains("PRODUCE");
        assertThat(second.path("assistant").path("toolCalls").size()).isZero();
        assertThat(second.path("consistencyFeedback").asText()).contains("consistency check");
    }

    @Test
    void transcriptIsFencedLikeEveryOtherCall() {
        Worker a = claimNew("lg-a");
        modelTurn(a, "k1");
        expireLease(a.run());
        Reply takeover = claim("lg-b");

        assertThat(transcript(a).code()).isEqualTo("LEASE_FENCE");
        Reply forB = ExternalWorkerFixture.call(internalServer.localPort(), "GET",
                "/internal/v1/runs/" + a.run() + "/transcript", SECRET,
                takeover.body().path("runToken").asText(), null);
        assertThat(forB.status()).isEqualTo(200);
        assertThat(forB.body().path("turns").size()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ helpers

    record Worker(UUID run, String token, List<Map<String, Object>> messages) {}

    private Worker claimNew(String workerId) {
        UUID run = fixture.createRun(LG);
        Reply reply = claim(workerId);
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body().path("runId").asText()).isEqualTo(run.toString());
        List<Map<String, Object>> messages = List.of(
                Map.of("role", "system", "content", reply.body().path("prompt").path("instructions").asText()),
                Map.of("role", "user", "content", "Decide whether to produce"));
        return new Worker(run, reply.body().path("runToken").asText(), messages);
    }

    private Reply claim(String workerId) {
        return ExternalWorkerFixture.call(internalServer.localPort(), "POST", "/internal/v1/runs:claim", SECRET, null,
                Map.of("workerId", workerId));
    }

    private UUID modelTurn(Worker w, String key) {
        List<Map<String, Object>> messages = new ArrayList<>(w.messages());
        messages.add(Map.of("role", "user", "content", key));
        Reply reply = ExternalWorkerFixture.call(internalServer.localPort(), "POST", CHAT_PATH, SECRET, w.token(),
                Map.of("messages", messages), Map.of("Idempotency-Key", key), null);
        assertThat(reply.status()).as("gateway -> %s", reply.body()).isEqualTo(200);
        return UUID.fromString(reply.body().path("id").asText());
    }

    private Reply submitFinal(Worker w, Map<String, Object> body) {
        return ExternalWorkerFixture.call(internalServer.localPort(), "POST", "/internal/v1/runs/" + w.run() + "/final",
                SECRET, w.token(), body);
    }

    private Reply transcript(Worker w) {
        return ExternalWorkerFixture.call(internalServer.localPort(), "GET",
                "/internal/v1/runs/" + w.run() + "/transcript", SECRET, w.token(), null);
    }

    private String mcpInitialize(Worker w) {
        Reply init = ExternalWorkerFixture.call(internalServer.localPort(), "POST", "/internal/mcp", SECRET, w.token(),
                Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params", Map.of(
                        "protocolVersion", "2025-06-18", "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "t", "version", "1"))), Map.of(), null);
        return init.header("Mcp-Session-Id");
    }

    private Reply mcpCall(Worker w, String session, String name, String callId) {
        return ExternalWorkerFixture.call(internalServer.localPort(), "POST", "/internal/mcp", SECRET, w.token(),
                Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/call", "params", Map.of(
                        "name", name, "arguments", Map.of("revisionId", fixture.revision.toString()),
                        "_meta", Map.of("craftpilot/callId", callId))),
                Map.of("Mcp-Session-Id", session), null);
    }

    private static void assertNotAFinalTurn(Reply reply) {
        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.code()).isEqualTo("NOT_A_FINAL_TURN");
    }

    /** A final answer; {@code inconsistent} adds a poll reading although survey_get_stats was never called. */
    private static String answer(String recommendation, String summary, List<UUID> evidenceIds,
                                 boolean inconsistent) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("recommendation", recommendation);
        out.put("summary", summary);
        out.put("evidenceIds", evidenceIds.stream().map(UUID::toString).toList());
        out.put("pollReadings", inconsistent
                ? List.of(Map.of("pollId", UUID.randomUUID().toString(), "option", "x", "votes", 3, "total", 5))
                : List.of());
        out.put("concerns", List.of());
        return ExternalWorkerFixture.JSON.writeValueAsString(out);
    }

    private void expireLease(UUID run) {
        jdbc.sql("UPDATE agent_run SET lease_until = clock_timestamp() - interval '1 second' WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).update();
    }

    private String runStatus(UUID run) {
        return jdbc.sql("SELECT status FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).query(String.class).single();
    }

    private String terminalReason(UUID run) {
        return jdbc.sql("SELECT coalesce(terminal_reason, '') FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).query(String.class).single();
    }

    private String ticketStatus(UUID run) {
        return jdbc.sql("""
                SELECT t.status FROM ticket t JOIN agent_run r ON r.merchant_id = t.merchant_id AND r.ticket_id = t.id
                WHERE r.merchant_id = :m AND r.id = :id
                """).param("m", fixture.merchant).param("id", run).query(String.class).single();
    }

    private String taskStatus(UUID run) {
        return jdbc.sql("""
                SELECT status FROM agent_task WHERE merchant_id = :m AND run_id = :run AND logical_key = 'research-main'
                """).param("m", fixture.merchant).param("run", run).query(String.class).single();
    }

    private long events(UUID run, String type) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM runtime_event WHERE merchant_id = :m AND run_id = :run AND event_type = :type
                """).param("m", fixture.merchant).param("run", run).param("type", type).query(Long.class).single();
    }

    private static String jdbcUrl() {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=craftpilot_app,public";
    }
}
