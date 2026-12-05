package com.craftpilot;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.runtime.context.ContextBuilder;
import com.craftpilot.runtime.release.AgentSpecResolver;
import com.craftpilot.runtime.workflow.AgentLoop;
import com.craftpilot.runtime.worker.RunWorker;
import com.sun.net.httpserver.HttpServer;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * S4: the context the Java research loop sends to the model, driven end to end through the real AgentLoop with a
 * scripted chat stub that records every request.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class ContextAssemblyTest {
    static final ObjectMapper JSON = new ObjectMapper();
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-context";

    /** Replies (assistant messages) the chat stub returns in order; when empty it answers with a final text. */
    static final ConcurrentLinkedQueue<Map<String, Object>> SCRIPT = new ConcurrentLinkedQueue<>();
    static final List<JsonNode> REQUESTS = new CopyOnWriteArrayList<>();
    /** Statements prepared on the current thread while counting is on (see {@link CountingDataSource}). */
    static final ThreadLocal<int[]> STATEMENTS = new ThreadLocal<>();
    private static HttpServer stub;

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
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/v1/embeddings", exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, "{\"data\":[{\"embedding\":" + vectorJson() + "}],\"usage\":{\"total_tokens\":8}}");
        });
        stub.createContext("/v1/chat/completions", exchange -> {
            JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
            REQUESTS.add(request);
            // like the provider: with tool_choice none the model cannot call a tool
            Map<String, Object> message = "none".equals(request.path("tool_choice").asText()) ? null : SCRIPT.poll();
            if (message == null) {
                message = text("{\"recommendation\":\"HOLD\",\"summary\":\"done\",\"evidenceIds\":[]}");
            }
            respond(exchange, JSON.writeValueAsString(Map.of("id", "chatcmpl-" + REQUESTS.size(),
                    "choices", List.of(Map.of("finish_reason", message.containsKey("tool_calls") ? "tool_calls" : "stop",
                            "message", message)),
                    "usage", Map.of("prompt_tokens", 400, "completion_tokens", 40))));
        });
        stub.start();
        String base = "http://127.0.0.1:" + stub.getAddress().getPort();
        config.add("CRAFTPILOT_JDBC_URL", ContextAssemblyTest::jdbcUrl);
        config.add("CRAFTPILOT_POSTGRES_USER", POSTGRES::getUsername);
        config.add("CRAFTPILOT_POSTGRES_PASSWORD", POSTGRES::getPassword);
        config.add("CRAFTPILOT_REDIS_HOST", REDIS::getHost);
        config.add("CRAFTPILOT_REDIS_PORT", () -> REDIS.getMappedPort(6379).toString());
        config.add("CRAFTPILOT_MINIO_ENDPOINT", () -> "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000));
        config.add("CRAFTPILOT_MINIO_ACCESS_KEY", () -> MINIO_USER);
        config.add("CRAFTPILOT_MINIO_SECRET_KEY", () -> MINIO_PASSWORD);
        config.add("CRAFTPILOT_MINIO_BUCKET", () -> BUCKET);
        config.add("craftpilot.auth.dev-enabled", () -> "true");
        config.add("craftpilot.openai.base-url", () -> base);
        config.add("craftpilot.openai.api-key", () -> "test-key");
        config.add("craftpilot.chat.base-url", () -> base);
        config.add("craftpilot.chat.api-key", () -> "test-chat-key");
        config.add("craftpilot.chat.max-retries", () -> "0");
        config.add("craftpilot.outbox.dispatch-enabled", () -> "false");
        config.add("craftpilot.runtime.worker-enabled", () -> "false");
        config.add("craftpilot.runtime.research-token-budget", () -> "60000");
    }

    @TestConfiguration
    static class Counting {
        @Bean
        static BeanPostProcessor countingDataSource() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    return bean instanceof DataSource ds ? CountingDataSource.wrap(ds) : bean;
                }
            };
        }
    }

    @AfterAll
    static void stopStub() {
        stub.stop(0);
    }

    @Autowired JdbcClient jdbc;
    @Autowired RunWorker worker;
    @Autowired ContextBuilder contexts;
    @Autowired AgentSpecResolver specs;

    static ExternalWorkerFixture fixture;
    static UUID evidence;

    @BeforeAll
    static void fixtures(@Autowired JdbcClient jdbc, @Autowired PasswordEncoder encoder,
                         @Autowired MinioClient minio, @Autowired TestRestTemplate rest) throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        fixture = ExternalWorkerFixture.create(jdbc, encoder, rest);
        evidence = fixture.evidence(jdbc, encoder, "颜色好看，就是有点掉毛");
    }

    @Autowired AgentLoop loop;

    @BeforeEach
    void reset() {
        ReflectionTestUtils.setField(loop, "contextMode", "legacy");
        ReflectionTestUtils.setField(loop, "turnAwareness", false);
        SCRIPT.clear();
        REQUESTS.clear();
        jdbc.sql("""
                UPDATE agent_run SET status = 'CANCELLED', updated_at = clock_timestamp()
                WHERE merchant_id = :m AND status IN ('QUEUED','RUNNING','RECOVERING','CANCEL_REQUESTED')
                """).param("m", fixture.merchant).update();
    }

    @Test
    void historyIsLoadedWithTheSameNumberOfQueriesWhateverTheNumberOfTurns() {
        UUID shortRun = runWithToolTurns(2);
        UUID longRun = runWithToolTurns(7);
        assertThat(committedTurns(longRun)).isEqualTo(8);

        int forShort = statementsToBuild(shortRun);
        int forLong = statementsToBuild(longRun);

        assertThat(forLong).isEqualTo(forShort);
        assertThat(forLong).isLessThanOrEqualTo(5);
    }

    @Test
    void theSnapshotRecordsThePromptVersionModelOutputCapEvidenceSentAndTurnsLeftOut() {
        SCRIPT.add(toolTurn(call("s1", "evidence_search",
                Map.of("revisionId", fixture.revision.toString(), "query", "掉毛"))));
        UUID run = runWithToolTurns(6);

        var spec = specs.research();
        List<Map<String, Object>> snapshots = jdbc.sql("""
                SELECT t.turn_no, c.instruction_version, c.model_name, c.max_output_tokens,
                       c.evidence_refs_json::text AS refs, c.omitted_reason
                FROM agent_turn t JOIN context_snapshot c ON c.merchant_id = t.merchant_id AND c.id = t.context_id
                WHERE t.merchant_id = :m AND t.run_id = :run ORDER BY t.turn_no
                """).param("m", fixture.merchant).param("run", run).query().listOfRows();
        assertThat(snapshots).hasSize(8);
        for (Map<String, Object> s : snapshots) {
            assertThat(s.get("instruction_version")).isEqualTo(spec.id() + "@" + spec.version());
            assertThat(s.get("model_name")).isEqualTo("gpt-4o-mini");
            assertThat(s.get("max_output_tokens")).isEqualTo(800);
        }
        // turn 2 sees the search result; by turn 8 the 6-turn window has dropped turn 1 and its evidence
        assertThat(JSON.readTree((String) snapshots.get(1).get("refs")).toString()).contains(evidence.toString());
        assertThat(snapshots.get(1).get("omitted_reason")).isEqualTo("");
        assertThat(JSON.readTree((String) snapshots.get(7).get("refs"))).isEmpty();
        assertThat(snapshots.get(7).get("omitted_reason")).isEqualTo("window: turns 1-1 not sent (last 6 kept)");
    }

    @Test
    void layeredModeSendsTheTaskCardTheLedgerASummaryCardAndTheLastTwoTurns() {
        ReflectionTestUtils.setField(loop, "contextMode", "layered");
        String rev = fixture.revision.toString();
        SCRIPT.add(toolTurn(call("l1", "survey_get_stats", Map.of("revisionId", rev))));
        SCRIPT.add(toolTurn(call("l2", "evidence_search", Map.of("revisionId", rev, "query", "掉毛"))));
        SCRIPT.add(toolTurn(call("l3", "evidence_verify", Map.of("evidenceId", evidence.toString()))));
        SCRIPT.add(toolTurn(call("l4", "survey_get_stats", Map.of("revisionId", rev))));
        UUID run = fixture.createRun("launch-research-r3");
        assertThat(worker.claimAndRun(1)).isEqualTo(1);

        JsonNode last = REQUESTS.get(4).path("messages");
        assertThat(last.get(0).path("role").asText()).isEqualTo("system");
        assertThat(last.get(1).path("content").asText()).startsWith("Task card").contains("Survey: " + fixture.surveyId);
        assertThat(last.get(2).path("content").asText()).startsWith("Fact ledger")
                .contains("verified valid by evidence_verify: " + evidence, "\"掉毛\": ");
        assertThat(last.get(3).path("content").asText()).startsWith("Earlier turns").contains("Turn 1:", "Turn 2:",
                evidence.toString());
        List<String> toolIds = new java.util.ArrayList<>();
        last.forEach(m -> {
            if ("tool".equals(m.path("role").asText())) {
                toolIds.add(m.path("tool_call_id").asText());
            }
        });
        assertThat(toolIds).containsExactly("l3", "l4");

        Map<String, Object> snapshot = jdbc.sql("""
                SELECT c.context_mode, c.layers_json::text AS layers, c.omitted_reason, c.evidence_refs_json::text AS refs
                FROM agent_turn t JOIN context_snapshot c ON c.merchant_id = t.merchant_id AND c.id = t.context_id
                WHERE t.merchant_id = :m AND t.run_id = :run AND t.turn_no = 5
                """).param("m", fixture.merchant).param("run", run).query().singleRow();
        assertThat(snapshot.get("context_mode")).isEqualTo("layered");
        JsonNode layers = JSON.readTree((String) snapshot.get("layers"));
        assertThat(layers.path("verbatimTurns").toString()).isEqualTo("[3,4]");
        assertThat(layers.path("budget").asInt()).isPositive();
        assertThat(snapshot.get("omitted_reason")).isEqualTo("summarized turns 1,2");
        assertThat((String) snapshot.get("refs")).contains(evidence.toString());
    }

    @Test
    void aLayeredContextThatCannotFitTheRemainingBudgetFailsTheRunBeforeAnyModelCall() {
        ReflectionTestUtils.setField(loop, "contextMode", "layered");
        UUID run = fixture.createRun("launch-research-r3");
        jdbc.sql("UPDATE agent_run SET token_budget = 900 WHERE merchant_id = :m AND id = :run")
                .param("m", fixture.merchant).param("run", run).update();

        assertThat(worker.claimAndRun(1)).isEqualTo(1);

        Map<String, Object> state = jdbc.sql("""
                SELECT r.status, r.terminal_reason, r.tokens_used, t.status AS ticket_status,
                       (SELECT COUNT(*) FROM budget_reservation b WHERE b.merchant_id = r.merchant_id AND b.run_id = r.id)
                           AS reservations
                FROM agent_run r JOIN ticket t ON t.merchant_id = r.merchant_id AND t.id = r.ticket_id
                WHERE r.merchant_id = :m AND r.id = :run
                """).param("m", fixture.merchant).param("run", run).query().singleRow();
        assertThat(state.get("status")).isEqualTo("FAILED");
        assertThat(state.get("terminal_reason")).isEqualTo("CONTEXT_BUDGET_EXCEEDED");
        assertThat(state.get("ticket_status")).isEqualTo("FAILED");
        assertThat(state.get("tokens_used")).isEqualTo(0);
        assertThat(state.get("reservations")).isEqualTo(0L);
        assertThat(REQUESTS).isEmpty();
    }

    @Test
    void withoutTurnAwarenessThereIsNoTurnNoticeAndToolsStayAvailable() {
        UUID run = runWithToolTurns(2);
        assertThat(REQUESTS).allSatisfy(r -> {
            assertThat(r.path("tool_choice").asText()).isEqualTo("auto");
            assertThat(r.path("messages").toString()).doesNotContain("Turn budget");
        });
        assertThat(events(run, "CONTROLLED_FINAL_TURN")).isZero();
    }

    @Test
    void turnAwarenessTellsTheRemainingTurnsAndTheLastTurnHasNoToolsInBothModes() {
        ReflectionTestUtils.setField(loop, "turnAwareness", true);
        for (String mode : List.of("legacy", "layered")) {
            ReflectionTestUtils.setField(loop, "contextMode", mode);
            REQUESTS.clear();
            SCRIPT.clear();
            for (int i = 1; i <= 5; i++) {
                SCRIPT.add(toolTurn(call(mode + i, "survey_get_stats", Map.of("revisionId", fixture.revision.toString()))));
            }
            UUID run = fixture.createRun("launch-research-r3");
            jdbc.sql("UPDATE agent_run SET max_turns = 3 WHERE merchant_id = :m AND id = :run")
                    .param("m", fixture.merchant).param("run", run).update();

            assertThat(worker.claimAndRun(1)).isEqualTo(1);

            assertThat(REQUESTS).as(mode).hasSize(3);
            assertThat(lastMessage(REQUESTS.get(0))).as(mode)
                    .isEqualTo("Turn budget: this is turn 1 of 3; 2 more turn(s) after this one.");
            assertThat(lastMessage(REQUESTS.get(1))).as(mode)
                    .isEqualTo("Turn budget: this is turn 2 of 3; 1 more turn(s) after this one.");
            assertThat(lastMessage(REQUESTS.get(2))).as(mode).startsWith("Turn budget: this is turn 3 of 3, the last one.");
            assertThat(REQUESTS.subList(0, 2)).allSatisfy(r -> assertThat(r.path("tool_choice").asText()).isEqualTo("auto"));
            assertThat(REQUESTS.get(2).path("tool_choice").asText()).as(mode).isEqualTo("none");
            assertThat(REQUESTS.get(2).path("tools")).as(mode).isNotEmpty();
            assertThat(events(run, "CONTROLLED_FINAL_TURN")).as(mode).isEqualTo(1);
            assertThat(jdbc.sql("SELECT terminal_reason IS DISTINCT FROM 'MAX_TURNS_EXCEEDED' FROM agent_run "
                    + "WHERE merchant_id = :m AND id = :run").param("m", fixture.merchant).param("run", run)
                    .query(Boolean.class).single()).as(mode).isTrue();
        }
    }

    // ---------------------------------------------------------------- helpers

    static String lastMessage(JsonNode request) {
        JsonNode messages = request.path("messages");
        return messages.get(messages.size() - 1).path("content").asText();
    }

    long events(UUID run, String type) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM runtime_event WHERE merchant_id = :m AND run_id = :run AND event_type = :type
                """).param("m", fixture.merchant).param("run", run).param("type", type).query(Long.class).single();
    }

    /** A research run whose model asks for {@code n} tool turns (one survey_get_stats call each), then answers. */
    UUID runWithToolTurns(int n) {
        for (int i = 1; i <= n; i++) {
            SCRIPT.add(toolTurn(call("c" + i, "survey_get_stats", Map.of("revisionId", fixture.revision.toString()))));
        }
        UUID run = fixture.createRun("launch-research-r3");
        assertThat(worker.claimAndRun(1)).isEqualTo(1);
        return run;
    }

    int statementsToBuild(UUID run) {
        Map<String, Object> ids = jdbc.sql("""
                SELECT r.ticket_id, t.id AS task_id FROM agent_run r
                JOIN agent_task t ON t.merchant_id = r.merchant_id AND t.run_id = r.id
                WHERE r.merchant_id = :m AND r.id = :run
                """).param("m", fixture.merchant).param("run", run).query().singleRow();
        STATEMENTS.set(new int[1]);
        try {
            contexts.buildMessages(fixture.merchant, fixture.surveyId, run, (UUID) ids.get("ticket_id"),
                    (UUID) ids.get("task_id"), "SYS", "Decide");
            return STATEMENTS.get()[0];
        } finally {
            STATEMENTS.remove();
        }
    }

    long committedTurns(UUID run) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM agent_turn WHERE merchant_id = :m AND run_id = :run AND status = 'RESPONSE_COMMITTED'
                """).param("m", fixture.merchant).param("run", run).query(Long.class).single();
    }

    static Map<String, Object> call(String id, String name, Map<String, Object> args) {
        return Map.of("id", id, "type", "function",
                "function", Map.of("name", name, "arguments", JSON.writeValueAsString(args)));
    }

    @SafeVarargs
    static Map<String, Object> toolTurn(Map<String, Object>... calls) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", null);
        message.put("tool_calls", List.of(calls));
        return message;
    }

    static Map<String, Object> text(String content) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", content);
        return message;
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String vectorJson() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < 1536; i++) {
            sb.append(i == 0 ? "" : ",").append("0.5");
        }
        return sb.append(']').toString();
    }

    private static String jdbcUrl() {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=craftpilot_app,public";
    }

    /** Counts statements prepared on a thread while {@link #STATEMENTS} is set; otherwise a plain pass-through. */
    static final class CountingDataSource {
        private CountingDataSource() {
        }

        static DataSource wrap(DataSource target) {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                    new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                        Object result = invoke(target, method, args);
                        return result instanceof Connection c ? connection(c) : result;
                    });
        }

        private static Connection connection(Connection target) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        String name = method.getName();
                        int[] counter = STATEMENTS.get();
                        if (counter != null && (name.equals("prepareStatement") || name.equals("createStatement")
                                || name.equals("prepareCall"))) {
                            counter[0]++;
                        }
                        return invoke(target, method, args);
                    });
        }

        private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException ex) {
                throw ex.getCause();
            }
        }
    }
}
