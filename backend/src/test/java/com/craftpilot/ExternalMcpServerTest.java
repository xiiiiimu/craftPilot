package com.craftpilot;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.ExternalWorkerFixture.Reply;
import com.craftpilot.runtime.external.InternalServer;
import com.craftpilot.runtime.external.RunTokenClaims;
import com.craftpilot.runtime.external.RunTokenService;
import com.craftpilot.runtime.tool.ToolBroker;
import com.sun.net.httpserver.HttpServer;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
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
 * S1-4 (contract section 5): the MCP server external workers execute tools through. Every tools/call is bound to a
 * call the model actually made in the run's latest committed turn (same call id, name and arguments) and goes
 * through {@code ToolBroker.dispatch}; fencing and cancellation are refused before the broker writes anything.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class ExternalMcpServerTest {
    static final String LG = "launch-research-lg";
    static final String SECRET = "worker-secret-" + UUID.randomUUID() + UUID.randomUUID();
    static final String TOKEN_KEY = "run-token-key-" + UUID.randomUUID() + UUID.randomUUID();
    static final String CHAT_PATH = "/internal/llm/v1/chat/completions";
    static final String MCP_PATH = "/internal/mcp";
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-external-mcp";

    /** Prefix of the call ids the chat stub hands out, so consecutive turns have different ids. */
    static final AtomicReference<String> CALL_PREFIX = new AtomicReference<>("t1");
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
        chatStub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        chatStub.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String p = CALL_PREFIX.get();
            String args = "{\\\"revisionId\\\":\\\"" + fixture.revision + "\\\"}";
            String body = """
                    {"id":"chatcmpl-mcp","choices":[{"index":0,"finish_reason":"tool_calls","message":{
                    "role":"assistant","content":null,"tool_calls":[
                    {"id":"%s_stats","type":"function","function":{"name":"survey_get_stats","arguments":"%s"}},
                    {"id":"%s_sample","type":"function","function":{"name":"sample_get_snapshot","arguments":"%s"}}
                    ]}}],"usage":{"prompt_tokens":100,"completion_tokens":20}}
                    """.formatted(p, args, p, args);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("x-request-id", "req_mcp_" + UUID.randomUUID());
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        chatStub.start();

        config.add("CRAFTPILOT_JDBC_URL", ExternalMcpServerTest::jdbcUrl);
        config.add("CRAFTPILOT_POSTGRES_USER", POSTGRES::getUsername);
        config.add("CRAFTPILOT_POSTGRES_PASSWORD", POSTGRES::getPassword);
        config.add("CRAFTPILOT_REDIS_HOST", REDIS::getHost);
        config.add("CRAFTPILOT_REDIS_PORT", () -> REDIS.getMappedPort(6379).toString());
        config.add("CRAFTPILOT_MINIO_ENDPOINT", () -> "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000));
        config.add("CRAFTPILOT_MINIO_ACCESS_KEY", () -> MINIO_USER);
        config.add("CRAFTPILOT_MINIO_SECRET_KEY", () -> MINIO_PASSWORD);
        config.add("CRAFTPILOT_MINIO_BUCKET", () -> BUCKET);
        config.add("craftpilot.auth.dev-enabled", () -> "true");
        config.add("craftpilot.openai.base-url", () -> "http://127.0.0.1:9");
        config.add("craftpilot.openai.api-key", () -> "test-key");
        config.add("craftpilot.chat.base-url", () -> "http://127.0.0.1:" + chatStub.getAddress().getPort());
        config.add("craftpilot.chat.api-key", () -> "test-chat-key");
        config.add("craftpilot.outbox.dispatch-enabled", () -> "false");
        config.add("craftpilot.runtime.worker-enabled", () -> "false");
        config.add("craftpilot.internal.enabled", () -> "true");
        config.add("craftpilot.internal.port", () -> "0");
        config.add("craftpilot.internal.worker-secret", () -> SECRET);
        config.add("craftpilot.internal.run-token-key", () -> TOKEN_KEY);
    }

    @AfterAll
    static void stopStub() {
        chatStub.stop(0);
    }

    @Autowired JdbcClient jdbc;
    @Autowired InternalServer internalServer;
    @Autowired RunTokenService tokens;
    @Autowired ToolBroker broker;

    static ExternalWorkerFixture fixture;

    @BeforeAll
    static void fixtures(@Autowired JdbcClient jdbc, @Autowired PasswordEncoder encoder,
                         @Autowired MinioClient minio, @Autowired TestRestTemplate rest) throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        fixture = ExternalWorkerFixture.create(jdbc, encoder, rest);
    }

    @BeforeEach
    void reset() {
        jdbc.sql("""
                UPDATE agent_run SET status = 'CANCELLED', updated_at = clock_timestamp()
                WHERE merchant_id = :m AND status IN ('QUEUED','RUNNING','RECOVERING','CANCEL_REQUESTED')
                """).param("m", fixture.merchant).update();
        CALL_PREFIX.set("t1");
    }

    // ------------------------------------------------------------------ protocol

    @Test
    void initializeOpensASessionAndToolsListMatchesTheGatewayTools() {
        Worker w = claimNew("lg-a");

        Reply init = rpc(w.token(), null, "initialize", Map.of("protocolVersion", "2025-06-18",
                "capabilities", Map.of(), "clientInfo", Map.of("name", "test", "version", "1")));
        assertThat(init.status()).isEqualTo(200);
        assertThat(init.body().path("result").path("protocolVersion").asText()).isEqualTo("2025-06-18");
        assertThat(init.body().path("result").path("capabilities").has("tools")).isTrue();
        String session = init.header("Mcp-Session-Id");
        assertThat(session).isNotBlank();

        assertThat(rpc(w.token(), session, null, "notifications/initialized", Map.of()).status()).isEqualTo(202);
        assertThat(rpc(w.token(), session, "ping", Map.of()).body().path("result").isObject()).isTrue();

        JsonNode list = rpc(w.token(), session, "tools/list", Map.of()).body().path("result").path("tools");
        assertThat(list.size()).isEqualTo(6);
        Map<String, Object> gatewayTools = new LinkedHashMap<>();
        for (Map<String, Object> tool : broker.toolSchemas()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> fn = (Map<String, Object>) tool.get("function");
            gatewayTools.put(String.valueOf(fn.get("name")), fn.get("parameters"));
        }
        for (JsonNode tool : list) {
            assertThat(gatewayTools).containsKey(tool.path("name").asText());
            assertThat(tool.path("inputSchema")).isEqualTo(
                    ExternalWorkerFixture.JSON.valueToTree(gatewayTools.get(tool.path("name").asText())));
        }
    }

    @Test
    void requestsWithoutAValidSessionAreRefusedAndGetIsNotAllowed() {
        Worker w = claimNew("lg-a");

        Reply noSession = rpc(w.token(), null, "tools/list", Map.of());
        assertThat(noSession.status()).isEqualTo(400);
        Reply unknown = rpc(w.token(), UUID.randomUUID().toString(), "tools/list", Map.of());
        assertThat(unknown.status()).isEqualTo(404);
        Reply get = ExternalWorkerFixture.call(internalServer.localPort(), "GET", MCP_PATH, SECRET, w.token(), null);
        assertThat(get.status()).isEqualTo(405);
    }

    @Test
    void sessionIsBoundToTheEpochANewWorkerMustInitializeAgain() {
        Worker a = claimNew("lg-a");
        String session = initialize(a.token());
        expireLease(a.run());
        Reply takeover = claim("lg-b");
        String tokenB = takeover.body().path("runToken").asText();

        Reply reply = rpc(tokenB, session, "tools/list", Map.of());

        assertThat(reply.status()).isEqualTo(404);
        assertThat(rpc(tokenB, initialize(tokenB), "tools/list", Map.of()).status()).isEqualTo(200);
    }

    // ------------------------------------------------------------------ binding to the model's calls

    @Test
    void callTheModelMadeIsDispatchedThroughTheBrokerAndRecordedLikeTheJavaLoop() {
        Worker w = claimNew("lg-a");
        UUID turn = modelTurn(w, "k1");
        String session = initialize(w.token());

        Reply reply = toolsCall(w.token(), session, "survey_get_stats", Map.of("revisionId", fixture.revision),
                "t1_stats");

        assertThat(reply.status()).isEqualTo(200);
        JsonNode result = reply.body().path("result");
        assertThat(result.path("isError").asBoolean()).isFalse();
        assertThat(result.path("structuredContent").isObject()).isTrue();
        assertThat(ExternalWorkerFixture.JSON.readTree(result.path("content").get(0).path("text").asText()))
                .isEqualTo(result.path("structuredContent"));
        Map<String, Object> row = jdbc.sql("""
                SELECT ti.turn_id, ti.ordinal, ti.lease_epoch, ti.status, ti.arguments_json::text AS args,
                       ti.operation_key, d.remote_request_id
                FROM tool_invocation ti
                JOIN tool_dispatch_attempt d ON d.merchant_id = ti.merchant_id AND d.invocation_id = ti.id
                WHERE ti.merchant_id = :m AND ti.run_id = :run
                """).param("m", fixture.merchant).param("run", w.run()).query().singleRow();
        assertThat(row.get("turn_id")).isEqualTo(turn);
        assertThat(row.get("ordinal")).isEqualTo(0);
        assertThat(row.get("lease_epoch")).isEqualTo(1L);
        assertThat(row.get("status")).isEqualTo("SUCCEEDED");
        assertThat(row.get("remote_request_id")).isEqualTo("t1_stats");
        assertThat(String.valueOf(row.get("operation_key")))
                .startsWith(w.run() + ":" + turn + ":0:survey_get_stats:");
        assertThat(toolCallsUsed(w.run())).isEqualTo(1);
    }

    @Test
    void repeatingACallReturnsTheSameResultWithoutRunningOrCountingItAgain() {
        Worker w = claimNew("lg-a");
        modelTurn(w, "k1");
        String session = initialize(w.token());
        Reply first = toolsCall(w.token(), session, "survey_get_stats", Map.of("revisionId", fixture.revision),
                "t1_stats");

        Reply again = toolsCall(w.token(), session, "survey_get_stats", Map.of("revisionId", fixture.revision),
                "t1_stats");

        // same data; the replay comes from jsonb, so only the key order of the text form may differ
        assertThat(again.body().path("result").path("structuredContent"))
                .isEqualTo(first.body().path("result").path("structuredContent"));
        assertThat(ExternalWorkerFixture.JSON.readTree(
                again.body().path("result").path("content").get(0).path("text").asText()))
                .isEqualTo(first.body().path("result").path("structuredContent"));
        assertThat(again.body().path("result").path("isError").asBoolean()).isFalse();
        assertThat(invocations(w.run())).isEqualTo(1);
        assertThat(toolCallsUsed(w.run())).isEqualTo(1);
    }

    @Test
    void forgedCallIdIsRefused() {
        Worker w = claimNew("lg-a");
        modelTurn(w, "k1");
        String session = initialize(w.token());

        assertNotRequested(toolsCall(w.token(), session, "survey_get_stats",
                Map.of("revisionId", fixture.revision), "call_made_up"));
        assertNotRequested(toolsCall(w.token(), session, "survey_get_stats",
                Map.of("revisionId", fixture.revision), null));
        assertThat(invocations(w.run())).isZero();
        assertThat(toolCallsUsed(w.run())).isZero();
    }

    @Test
    void tamperedArgumentsOrADifferentToolNameAreRefused() {
        Worker w = claimNew("lg-a");
        modelTurn(w, "k1");
        String session = initialize(w.token());

        assertNotRequested(toolsCall(w.token(), session, "survey_get_stats",
                Map.of("revisionId", UUID.randomUUID()), "t1_stats"));
        assertNotRequested(toolsCall(w.token(), session, "survey_get_stats",
                Map.of("revisionId", fixture.revision, "extra", 1), "t1_stats"));
        assertNotRequested(toolsCall(w.token(), session, "evidence_search",
                Map.of("revisionId", fixture.revision), "t1_stats"));
        assertThat(invocations(w.run())).isZero();
    }

    @Test
    void callIdFromAnOlderTurnIsRefused() {
        Worker w = claimNew("lg-a");
        modelTurn(w, "k1");
        CALL_PREFIX.set("t2");
        modelTurn(w, "k2");
        String session = initialize(w.token());

        assertNotRequested(toolsCall(w.token(), session, "survey_get_stats",
                Map.of("revisionId", fixture.revision), "t1_stats"));
        assertThat(toolsCall(w.token(), session, "survey_get_stats", Map.of("revisionId", fixture.revision),
                "t2_stats").body().path("result").path("isError").asBoolean()).isFalse();
        assertThat(invocations(w.run())).isEqualTo(1);
    }

    @Test
    void businessErrorsComeBackAsToolErrorsWithOnlyTheCode() {
        Worker w = claimNew("lg-a");
        modelTurn(w, "k1");
        String session = initialize(w.token());
        jdbc.sql("UPDATE agent_run SET max_tool_calls = 0 WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", w.run()).update();

        Reply reply = toolsCall(w.token(), session, "survey_get_stats", Map.of("revisionId", fixture.revision),
                "t1_stats");

        assertThat(reply.status()).isEqualTo(200);
        JsonNode result = reply.body().path("result");
        assertThat(result.path("isError").asBoolean()).isTrue();
        assertThat(result.path("structuredContent")).isEqualTo(
                ExternalWorkerFixture.JSON.valueToTree(Map.of("code", "MAX_TOOL_CALLS_EXCEEDED")));
        assertThat(invocations(w.run())).isZero();
    }

    @Test
    void businessErrorEndsTheRunLikeTheJavaLoop() {
        Worker w = claimNew("lg-a");
        modelTurn(w, "k1");
        String session = initialize(w.token());
        jdbc.sql("UPDATE agent_run SET max_tool_calls = 0 WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", w.run()).update();

        Reply reply = toolsCall(w.token(), session, "survey_get_stats", Map.of("revisionId", fixture.revision),
                "t1_stats");

        assertThat(reply.body().path("result").path("isError").asBoolean()).isTrue();
        assertThat(jdbc.sql("SELECT status || ':' || terminal_reason FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", w.run()).query(String.class).single())
                .isEqualTo("FAILED:MAX_TOOL_CALLS_EXCEEDED");
        Reply next = toolsCall(w.token(), session, "sample_get_snapshot", Map.of("revisionId", fixture.revision),
                "t1_sample");
        assertThat(next.status()).isEqualTo(409);
        assertThat(next.body().path("error").path("data").path("code").asText()).isEqualTo("RUN_NOT_ACTIVE");
    }

    @Test
    void modelArgumentsThatAreNotJsonFailTheRunLikeTheJavaLoop() {
        Worker w = claimNew("lg-a");
        CALL_PREFIX.set("bad");
        modelTurn(w, "k1");
        jdbc.sql("""
                UPDATE agent_turn SET tool_batch_json = jsonb_set(tool_batch_json, '{0,arguments}', '"{not json"')
                WHERE merchant_id = :m AND run_id = :run
                """).param("m", fixture.merchant).param("run", w.run()).update();
        String session = initialize(w.token());

        Reply reply = toolsCall(w.token(), session, "survey_get_stats", Map.of(), "bad_stats");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body().path("result").path("isError").asBoolean()).isTrue();
        assertThat(jdbc.sql("SELECT status || ':' || terminal_reason FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", w.run()).query(String.class).single())
                .isEqualTo("FAILED:INVALID_REQUEST");
    }

    // ------------------------------------------------------------------ fencing: refused before the broker

    @Test
    void oldWorkerIsFencedAfterATakeoverAndWritesNothing() {
        Worker a = claimNew("lg-a");
        modelTurn(a, "k1");
        String session = initialize(a.token());
        expireLease(a.run());
        assertThat(claim("lg-b").status()).isEqualTo(200);

        Reply reply = toolsCall(a.token(), session, "survey_get_stats", Map.of("revisionId", fixture.revision),
                "t1_stats");

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.body().path("error").path("code").asInt()).isEqualTo(-32001);
        assertThat(reply.body().path("error").path("data").path("code").asText()).isEqualTo("LEASE_FENCE");
        assertThat(invocations(a.run())).isZero();
    }

    @Test
    void expiredTokenIsRejectedWith401AndAStretchedTokenStillHitsTheEpochFence() {
        Worker a = claimNew("lg-a");
        modelTurn(a, "k1");
        String session = initialize(a.token());
        RunTokenClaims claims = tokens.verify(a.token());
        String expired = tokens.issue(new RunTokenClaims(claims.merchantId(), claims.runId(), claims.surveyId(),
                claims.ticketId(), claims.taskId(), claims.leaseEpoch(), claims.workerId(),
                Instant.now().minusSeconds(1).toEpochMilli(), claims.revisionIds()));

        Reply rejected = toolsCall(expired, session, "survey_get_stats", Map.of("revisionId", fixture.revision),
                "t1_stats");
        assertThat(rejected.status()).isEqualTo(401);
        assertThat(rejected.body().path("error").path("data").path("code").asText()).isEqualTo("RUN_TOKEN_INVALID");

        // clock skew: the token still looks valid, but the run moved on to epoch 2
        String stretched = tokens.issue(new RunTokenClaims(claims.merchantId(), claims.runId(), claims.surveyId(),
                claims.ticketId(), claims.taskId(), claims.leaseEpoch(), claims.workerId(),
                Instant.now().plusSeconds(3600).toEpochMilli(), claims.revisionIds()));
        expireLease(a.run());
        assertThat(claim("lg-b").status()).isEqualTo(200);
        Reply fenced = toolsCall(stretched, session, "survey_get_stats", Map.of("revisionId", fixture.revision),
                "t1_stats");
        assertThat(fenced.status()).isEqualTo(409);
        assertThat(fenced.body().path("error").path("data").path("code").asText()).isEqualTo("LEASE_FENCE");
        assertThat(invocations(a.run())).isZero();
    }

    @Test
    void cancelledRunRefusesToolCalls() {
        Worker w = claimNew("lg-a");
        modelTurn(w, "k1");
        String session = initialize(w.token());
        fixture.cancelRun(w.run());

        Reply reply = toolsCall(w.token(), session, "survey_get_stats", Map.of("revisionId", fixture.revision),
                "t1_stats");

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.body().path("error").path("data").path("code").asText()).isEqualTo("RUN_CANCELLED");
        assertThat(invocations(w.run())).isZero();
    }

    @Test
    void newWorkerCompletesTheCallsTheOldOneLeftUnexecuted() {
        Worker a = claimNew("lg-a");
        modelTurn(a, "k1");
        String sessionA = initialize(a.token());
        toolsCall(a.token(), sessionA, "survey_get_stats", Map.of("revisionId", fixture.revision), "t1_stats");
        expireLease(a.run());
        Reply takeover = claim("lg-b");
        String tokenB = takeover.body().path("runToken").asText();
        String sessionB = initialize(tokenB);

        Reply again = toolsCall(tokenB, sessionB, "survey_get_stats", Map.of("revisionId", fixture.revision),
                "t1_stats");
        Reply rest = toolsCall(tokenB, sessionB, "sample_get_snapshot", Map.of("revisionId", fixture.revision),
                "t1_sample");

        assertThat(again.body().path("result").path("isError").asBoolean()).isFalse();
        assertThat(rest.body().path("result").path("isError").asBoolean()).isFalse();
        assertThat(invocations(a.run())).as("the finished call is not run twice").isEqualTo(2);
        assertThat(toolCallsUsed(a.run())).isEqualTo(2);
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
        Map<String, Object> body = Map.of("messages", key.equals("k1") ? w.messages()
                : List.of(w.messages().get(0), w.messages().get(1), Map.of("role", "user", "content", key)));
        Reply reply = ExternalWorkerFixture.call(internalServer.localPort(), "POST", CHAT_PATH, SECRET, w.token(),
                body, Map.of("Idempotency-Key", key), null);
        assertThat(reply.status()).as("gateway -> %s", reply.body()).isEqualTo(200);
        return UUID.fromString(reply.body().path("id").asText());
    }

    private String initialize(String token) {
        Reply init = rpc(token, null, "initialize", Map.of("protocolVersion", "2025-06-18",
                "capabilities", Map.of(), "clientInfo", Map.of("name", "test", "version", "1")));
        assertThat(init.status()).as("initialize -> %s", init.body()).isEqualTo(200);
        return init.header("Mcp-Session-Id");
    }

    private Reply toolsCall(String token, String session, String name, Map<String, Object> arguments,
                            String callId) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("arguments", arguments);
        if (callId != null) {
            params.put("_meta", Map.of("craftpilot/callId", callId));
        }
        return rpc(token, session, "tools/call", params);
    }

    private Reply rpc(String token, String session, String method, Object params) {
        return rpc(token, session, UUID.randomUUID().toString(), method, params);
    }

    private Reply rpc(String token, String session, String id, String method, Object params) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        if (id != null) {
            body.put("id", id);
        }
        body.put("method", method);
        body.put("params", params);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json, text/event-stream");
        headers.put("MCP-Protocol-Version", "2025-06-18");
        if (session != null) {
            headers.put("Mcp-Session-Id", session);
        }
        return ExternalWorkerFixture.call(internalServer.localPort(), "POST", MCP_PATH, SECRET, token, body,
                headers, null);
    }

    private static void assertNotRequested(Reply reply) {
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body().path("error").path("code").asInt()).isEqualTo(-32602);
        assertThat(reply.body().path("error").path("data").path("code").asText())
                .isEqualTo("TOOL_CALL_NOT_REQUESTED");
    }

    private void expireLease(UUID run) {
        jdbc.sql("UPDATE agent_run SET lease_until = clock_timestamp() - interval '1 second' WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).update();
    }

    private long invocations(UUID run) {
        return jdbc.sql("SELECT COUNT(*) FROM tool_invocation WHERE merchant_id = :m AND run_id = :run")
                .param("m", fixture.merchant).param("run", run).query(Long.class).single();
    }

    private int toolCallsUsed(UUID run) {
        return jdbc.sql("SELECT tool_calls_used FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).query(Integer.class).single();
    }

    private static String jdbcUrl() {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=craftpilot_app,public";
    }
}
