package com.craftpilot;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.ExternalWorkerFixture.Reply;
import com.craftpilot.runtime.external.InternalServer;
import com.craftpilot.runtime.worker.RunWorker;
import com.sun.net.httpserver.HttpServer;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
 * S1-3 (contract section 4 and 2.5): the model gateway external workers call instead of the provider. One call is
 * one AgentLoop turn: context snapshot, turn + reservation, upstream call, settle, fenced commit. The focus is that no
 * exit path leaves a HELD reservation or skips the settle, and that retries with the same Idempotency-Key never call
 * the model or charge twice.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class ExternalModelGatewayTest {
    static final String LG = "launch-research-lg";
    static final String SECRET = "worker-secret-" + UUID.randomUUID() + UUID.randomUUID();
    static final String TOKEN_KEY = "run-token-key-" + UUID.randomUUID() + UUID.randomUUID();
    static final String CHAT_PATH = "/internal/llm/v1/chat/completions";
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-external-gateway";

    /** What the chat stub does with the next request. */
    enum Mode { TOOL_CALL, FINAL, ERROR_500, SLOW, BLOCK }

    static final AtomicReference<Mode> MODE = new AtomicReference<>(Mode.TOOL_CALL);
    static final AtomicInteger UPSTREAM_CALLS = new AtomicInteger();
    static final AtomicReference<JsonNode> LAST_UPSTREAM = new AtomicReference<>();
    static volatile CountDownLatch entered = new CountDownLatch(1);
    static volatile CountDownLatch release = new CountDownLatch(1);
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
        chatStub.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        chatStub.createContext("/v1/chat/completions", exchange -> {
            byte[] request = exchange.getRequestBody().readAllBytes();
            LAST_UPSTREAM.set(ExternalWorkerFixture.JSON.readTree(request));
            UPSTREAM_CALLS.incrementAndGet();
            Mode mode = MODE.get();
            int status = 200;
            String body;
            try {
                switch (mode) {
                    case ERROR_500 -> {
                        status = 500;
                        body = "{\"error\":\"boom\"}";
                    }
                    case SLOW -> {
                        Thread.sleep(3_000); // longer than craftpilot.chat.read-timeout-seconds
                        body = toolCallBody();
                    }
                    case BLOCK -> {
                        entered.countDown();
                        release.await(20, TimeUnit.SECONDS);
                        body = toolCallBody();
                    }
                    case FINAL -> body = finalBody();
                    default -> body = toolCallBody();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("x-request-id", "req_gw_" + UUID.randomUUID());
            try {
                exchange.sendResponseHeaders(status, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            } catch (IOException ignored) {
                // the gateway gave up (read timeout)
            }
        });
        chatStub.start();

        config.add("CRAFTPILOT_JDBC_URL", ExternalModelGatewayTest::jdbcUrl);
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
        config.add("craftpilot.chat.max-retries", () -> "0");
        config.add("craftpilot.chat.read-timeout-seconds", () -> "1");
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
    @Autowired RunWorker worker;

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
        MODE.set(Mode.TOOL_CALL);
        UPSTREAM_CALLS.set(0);
        LAST_UPSTREAM.set(null);
        entered = new CountDownLatch(1);
        release = new CountDownLatch(1);
    }

    // ------------------------------------------------------------------ one turn

    @Test
    void callCommitsATurnSettlesTheReservationAndAnswersInOpenAiShape() {
        Claimed run = claimNew("lg-a");

        Reply reply = chat(run, "k-1", run.messages());

        assertThat(reply.status()).isEqualTo(200);
        UUID turnId = UUID.fromString(reply.body().path("id").asText());
        assertThat(reply.header("X-CraftPilot-Turn-No")).isEqualTo("1");
        JsonNode message = reply.body().path("choices").get(0).path("message");
        assertThat(message.path("tool_calls").get(0).path("id").asText()).isEqualTo("call_stats");
        assertThat(message.path("tool_calls").get(0).path("function").path("name").asText())
                .isEqualTo("survey_get_stats");
        assertThat(reply.body().path("choices").get(0).path("finish_reason").asText()).isEqualTo("tool_calls");
        assertThat(reply.body().path("usage").path("prompt_tokens").asInt()).isEqualTo(120);

        assertThat(turnStatus(turnId)).isEqualTo("RESPONSE_COMMITTED");
        assertThat(jdbc.sql("SELECT idempotency_key FROM agent_turn WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", turnId).query(String.class).single()).isEqualTo("k-1");
        assertThat(reservations(run.id(), "SETTLED")).isEqualTo(1);
        assertThat(reservations(run.id(), "HELD")).isZero();
        assertThat(ledgerRows(run.id())).isEqualTo(1);
        assertThat(turnsUsed(run.id())).isEqualTo(1);
        assertThat(tokensUsed(run.id())).as("settled to the reported usage").isEqualTo(120 + 30);
        JsonNode snapshot = ExternalWorkerFixture.JSON.readTree(jdbc.sql("""
                SELECT c.messages_json::text FROM agent_turn t
                JOIN context_snapshot c ON c.merchant_id = t.merchant_id AND c.id = t.context_id
                WHERE t.merchant_id = :m AND t.id = :id
                """).param("m", fixture.merchant).param("id", turnId).query(String.class).single());
        assertThat(snapshot).as("the received messages, as sent").isEqualTo(
                ExternalWorkerFixture.JSON.valueToTree(run.messages()));
    }

    @Test
    void serverFixedParametersOverrideWhatTheWorkerSent() {
        Claimed run = claimNew("lg-a");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", "some-expensive-model");
        body.put("temperature", 1.9);
        body.put("max_tokens", 100_000);
        body.put("tools", List.of());
        body.put("tool_choice", "none");
        body.put("messages", run.messages());

        Reply reply = chatRaw(run, "k-override", body);

        assertThat(reply.status()).isEqualTo(200);
        JsonNode upstream = LAST_UPSTREAM.get();
        assertThat(upstream.path("model").asText()).isEqualTo("gpt-4o-mini");
        assertThat(upstream.path("temperature").asDouble()).isEqualTo(0.1);
        assertThat(upstream.path("max_tokens").asInt()).isEqualTo(800);
        assertThat(upstream.path("tool_choice").asText()).isEqualTo("auto");
        assertThat(upstream.path("tools").size()).isEqualTo(6);
        assertThat(reply.header("X-CraftPilot-Overridden"))
                .contains("model").contains("temperature").contains("max_tokens").contains("tools")
                .contains("tool_choice");
    }

    @Test
    void systemMessageMustBeExactlyTheHandedOutPrompt() {
        Claimed run = claimNew("lg-a");
        List<Map<String, Object>> altered = new ArrayList<>(run.messages());
        altered.set(0, Map.of("role", "system", "content", run.instructions() + " "));
        List<Map<String, Object>> twoSystems = new ArrayList<>(run.messages());
        twoSystems.add(Map.of("role", "system", "content", run.instructions()));
        List<Map<String, Object>> notFirst = List.of(run.messages().get(1), run.messages().get(0));

        for (List<Map<String, Object>> messages : List.of(altered, twoSystems, notFirst)) {
            Reply reply = chat(run, "k-" + UUID.randomUUID(), messages);
            assertThat(reply.status()).isEqualTo(422);
            assertThat(reply.code()).isEqualTo("PROMPT_MISMATCH");
        }
        assertThat(UPSTREAM_CALLS.get()).isZero();
        assertThat(turnsUsed(run.id())).isZero();
        assertThat(reservations(run.id(), null)).isZero();
    }

    @Test
    void streamingAndMissingIdempotencyKeyAreRejected() {
        Claimed run = claimNew("lg-a");
        Map<String, Object> streaming = new LinkedHashMap<>();
        streaming.put("stream", true);
        streaming.put("messages", run.messages());

        assertThat(chatRaw(run, "k-stream", streaming).status()).isEqualTo(400);
        Reply noKey = ExternalWorkerFixture.call(internalServer.localPort(), "POST", CHAT_PATH, SECRET, run.token(),
                Map.of("messages", run.messages()));
        assertThat(noKey.status()).isEqualTo(400);
        assertThat(noKey.code()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(UPSTREAM_CALLS.get()).isZero();
    }

    @Test
    void missingOrForeignRunTokenIsRejected() {
        Claimed run = claimNew("lg-a");

        Reply reply = ExternalWorkerFixture.call(internalServer.localPort(), "POST", CHAT_PATH, SECRET, null,
                Map.of("messages", run.messages()), Map.of("Idempotency-Key", "k"), null);

        assertThat(reply.status()).isEqualTo(401);
        assertThat(reply.code()).isEqualTo("RUN_TOKEN_INVALID");
    }

    // ------------------------------------------------------------------ idempotency

    @Test
    void retryWithTheSameKeyReplaysTheTurnWithoutCallingOrChargingAgain() {
        Claimed run = claimNew("lg-a");
        Reply first = chat(run, "k-same", run.messages());
        long tokens = tokensUsed(run.id());

        Reply second = chat(run, "k-same", run.messages());

        assertThat(second.status()).isEqualTo(200);
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(second.header("X-CraftPilot-Turn-No")).isEqualTo("1");
        assertThat(UPSTREAM_CALLS.get()).isEqualTo(1);
        assertThat(ledgerRows(run.id())).isEqualTo(1);
        assertThat(reservations(run.id(), null)).isEqualTo(1);
        assertThat(turnsUsed(run.id())).isEqualTo(1);
        assertThat(tokensUsed(run.id())).isEqualTo(tokens);
    }

    @Test
    void sameKeyWithADifferentBodyIsRefused() {
        Claimed run = claimNew("lg-a");
        chat(run, "k-reuse", run.messages());
        List<Map<String, Object>> other = new ArrayList<>(run.messages());
        other.add(Map.of("role", "user", "content", "something else"));

        Reply reply = chat(run, "k-reuse", other);

        assertThat(reply.status()).isEqualTo(422);
        assertThat(reply.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(UPSTREAM_CALLS.get()).isEqualTo(1);
    }

    @Test
    void sameKeyWhileTheFirstCallIsStillRunningIsRetryable() throws Exception {
        Claimed run = claimNew("lg-a");
        MODE.set(Mode.BLOCK);
        CompletableFuture<Reply> first = CompletableFuture.supplyAsync(() -> chat(run, "k-busy", run.messages()));
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

        Reply second = chat(run, "k-busy", run.messages());
        assertThat(second.status()).isEqualTo(409);
        assertThat(second.code()).isEqualTo("TURN_IN_PROGRESS");
        assertThat(second.body().path("retryable").asBoolean()).isTrue();

        release.countDown();
        assertThat(first.get(15, TimeUnit.SECONDS).status()).isEqualTo(200);
        assertThat(UPSTREAM_CALLS.get()).isEqualTo(1);
        assertThat(turnsUsed(run.id())).isEqualTo(1);
    }

    @Test
    void identicalRequestsArrivingTogetherCallTheModelAndChargeOnce() throws Exception {
        Claimed run = claimNew("lg-a");
        MODE.set(Mode.BLOCK);
        int parallel = 6;
        CountDownLatch go = new CountDownLatch(1);
        List<CompletableFuture<Reply>> replies = new ArrayList<>();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(parallel);
        try {
            for (int i = 0; i < parallel; i++) {
                replies.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        go.await();
                    } catch (InterruptedException ex) {
                        throw new IllegalStateException(ex);
                    }
                    return chat(run, "k-race", run.messages());
                }, pool));
            }
            go.countDown();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            // every request but the one holding the model call is answered while that call is still running
            List<Reply> early = new ArrayList<>();
            for (CompletableFuture<Reply> reply : replies) {
                try {
                    early.add(reply.get(200, TimeUnit.MILLISECONDS));
                } catch (java.util.concurrent.TimeoutException stillRunning) {
                    // the winner
                }
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (early.size() < parallel - 1 && System.nanoTime() < deadline) {
                early.clear();
                for (CompletableFuture<Reply> reply : replies) {
                    if (reply.isDone()) {
                        early.add(reply.get());
                    }
                }
                Thread.sleep(50);
            }
            assertThat(early).hasSize(parallel - 1);
            for (Reply r : early) {
                assertThat(r.status()).isEqualTo(409);
                assertThat(r.code()).isEqualTo("TURN_IN_PROGRESS");
                assertThat(r.body().path("retryable").asBoolean()).isTrue();
            }

            release.countDown();
            long ok = 0;
            for (CompletableFuture<Reply> reply : replies) {
                if (reply.get(15, TimeUnit.SECONDS).status() == 200) {
                    ok++;
                }
            }
            assertThat(ok).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(UPSTREAM_CALLS.get()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM agent_turn WHERE merchant_id = :m AND run_id = :run")
                .param("m", fixture.merchant).param("run", run.id()).query(Long.class).single()).isEqualTo(1);
        assertThat(reservations(run.id(), null)).as("losers' reservations rolled back").isEqualTo(1);
        assertThat(reservations(run.id(), "SETTLED")).isEqualTo(1);
        assertThat(turnsUsed(run.id())).isEqualTo(1);
        assertThat(ledgerRows(run.id())).isEqualTo(1);
        assertThat(tokensUsed(run.id())).isEqualTo(150);
        assertThat(chat(run, "k-race", run.messages()).status()).as("and replays afterwards").isEqualTo(200);
        assertThat(UPSTREAM_CALLS.get()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ failure paths: settle or release, never HELD

    @Test
    void upstreamErrorFailsTheTurnAndRunAndReleasesTheReservation() {
        Claimed run = claimNew("lg-a");
        MODE.set(Mode.ERROR_500);

        Reply reply = chat(run, "k-err", run.messages());

        assertThat(reply.status()).isEqualTo(502);
        assertThat(reply.code()).isEqualTo("MODEL_UPSTREAM_FAILED");
        assertThat(onlyTurnStatus(run.id())).isEqualTo("FAILED");
        assertThat(runStatus(run.id())).isEqualTo("FAILED");
        assertThat(terminalReason(run.id())).as("same reason as the Java loop").isEqualTo("MODEL_ApiFailure");
        assertThat(reservations(run.id(), "RELEASED")).isEqualTo(1);
        assertThat(reservations(run.id(), "HELD")).isZero();
        assertThat(ledgerRows(run.id())).isZero();
        assertThat(tokensUsed(run.id())).isZero();
    }

    @Test
    void upstreamTimeoutFailsTheTurnAndReleasesTheReservation() {
        Claimed run = claimNew("lg-a");
        MODE.set(Mode.SLOW);

        Reply reply = chat(run, "k-timeout", run.messages());

        assertThat(reply.status()).isEqualTo(502);
        assertThat(reply.code()).isEqualTo("MODEL_UPSTREAM_FAILED");
        assertThat(onlyTurnStatus(run.id())).isEqualTo("FAILED");
        assertThat(reservations(run.id(), "HELD")).isZero();
        assertThat(reservations(run.id(), "RELEASED")).isEqualTo(1);
    }

    @Test
    void workerDisconnectDoesNotStopTheCallItIsSettledAndCommittedAndCanBeReplayed() throws Exception {
        Claimed run = claimNew("lg-a");
        MODE.set(Mode.BLOCK);
        CompletableFuture<Throwable> gone = CompletableFuture.supplyAsync(() -> {
            try {
                ExternalWorkerFixture.call(internalServer.localPort(), "POST", CHAT_PATH, SECRET, run.token(),
                        Map.of("messages", run.messages()), Map.of("Idempotency-Key", "k-gone"),
                        Duration.ofMillis(500));
                return null;
            } catch (RuntimeException ex) {
                return ex;
            }
        });
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(gone.get(10, TimeUnit.SECONDS)).as("the worker gave up and disconnected").isNotNull();

        release.countDown();
        awaitTurnNotRequested(run.id());

        assertThat(onlyTurnStatus(run.id())).isEqualTo("RESPONSE_COMMITTED");
        assertThat(reservations(run.id(), "SETTLED")).isEqualTo(1);
        assertThat(reservations(run.id(), "HELD")).isZero();
        assertThat(ledgerRows(run.id())).isEqualTo(1);
        Reply replay = chat(run, "k-gone", run.messages());
        assertThat(replay.status()).isEqualTo(200);
        assertThat(UPSTREAM_CALLS.get()).isEqualTo(1);
        assertThat(ledgerRows(run.id())).isEqualTo(1);
    }

    @Test
    void leaseTakenOverDuringTheCallIsSettledAbandonedAndFenced() throws Exception {
        Claimed run = claimNew("lg-a");
        MODE.set(Mode.BLOCK);
        CompletableFuture<Reply> pending = CompletableFuture.supplyAsync(() -> chat(run, "k-a", run.messages()));
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

        expireLease(run.id());
        Reply takeover = claim("lg-b");
        assertThat(takeover.status()).isEqualTo(200);
        release.countDown();
        Reply reply = pending.get(15, TimeUnit.SECONDS);

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.code()).isEqualTo("LEASE_FENCE");
        assertThat(reply.body().has("choices")).as("no model result for a fenced worker").isFalse();
        assertThat(onlyTurnStatus(run.id())).isEqualTo("ABANDONED");
        assertThat(jdbc.sql("SELECT response_content IS NOT NULL OR tool_batch_json IS NOT NULL FROM agent_turn WHERE merchant_id = :m AND run_id = :run")
                .param("m", fixture.merchant).param("run", run.id()).query(Boolean.class).single())
                .as("kept for audit").isTrue();
        assertThat(reservations(run.id(), "SETTLED")).isEqualTo(1);
        assertThat(reservations(run.id(), "HELD")).isZero();
        assertThat(ledgerRows(run.id())).isEqualTo(1);
        assertThat(runStatus(run.id())).as("the new worker keeps the run").isEqualTo("RECOVERING");
    }

    @Test
    void runCancelledDuringTheCallIsSettledAbandonedAndReported() throws Exception {
        Claimed run = claimNew("lg-a");
        MODE.set(Mode.BLOCK);
        CompletableFuture<Reply> pending = CompletableFuture.supplyAsync(() -> chat(run, "k-c", run.messages()));
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

        fixture.cancelRun(run.id());
        release.countDown();
        Reply reply = pending.get(15, TimeUnit.SECONDS);

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.code()).isEqualTo("RUN_CANCELLED");
        assertThat(onlyTurnStatus(run.id())).isEqualTo("ABANDONED");
        assertThat(reservations(run.id(), "SETTLED")).isEqualTo(1);
        assertThat(reservations(run.id(), "HELD")).isZero();
        assertThat(ledgerRows(run.id())).isEqualTo(1);
        assertThat(worker.claimAndRun(1)).isEqualTo(1);
        assertThat(runStatus(run.id())).isEqualTo("CANCELLED");
    }

    @Test
    void callAfterTheLeaseWasLostNeverReachesTheModel() {
        Claimed run = claimNew("lg-a");
        String token = run.token();
        fixture.cancelRun(run.id());

        Reply reply = chat(run, "k-late", run.messages());

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.code()).isEqualTo("RUN_CANCELLED");
        assertThat(UPSTREAM_CALLS.get()).isZero();
        assertThat(reservations(run.id(), null)).isZero();
        assertThat(token).isNotBlank();
    }

    // ------------------------------------------------------------------ budget: same reasons as the Java loop

    @Test
    void maxTurnsFailsTheRunWithTheJavaLoopReason() {
        Claimed run = claimNew("lg-a");
        jdbc.sql("UPDATE agent_run SET max_turns = 1 WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run.id()).update();
        assertThat(chat(run, "k-t1", run.messages()).status()).isEqualTo(200);

        Reply reply = chat(run, "k-t2", run.messages());

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.code()).isEqualTo("MAX_TURNS_EXCEEDED");
        assertThat(runStatus(run.id())).isEqualTo("FAILED");
        assertThat(terminalReason(run.id())).isEqualTo("MAX_TURNS_EXCEEDED");
        assertThat(UPSTREAM_CALLS.get()).isEqualTo(1);
        assertThat(reservations(run.id(), "HELD")).isZero();
    }

    @Test
    void tokenBudgetFailsTheRunWithTheJavaLoopReason() {
        Claimed run = claimNew("lg-a");
        jdbc.sql("UPDATE agent_run SET token_budget = 100 WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run.id()).update();

        Reply reply = chat(run, "k-budget", run.messages());

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.code()).isEqualTo("TOKEN_BUDGET_EXCEEDED");
        assertThat(terminalReason(run.id())).isEqualTo("TOKEN_BUDGET_EXCEEDED");
        assertThat(turnsUsed(run.id())).as("a refused reservation does not count the turn").isZero();
        assertThat(UPSTREAM_CALLS.get()).isZero();
    }

    // ------------------------------------------------------------------ helpers

    record Claimed(UUID id, String token, String instructions, List<Map<String, Object>> messages) {}

    private Claimed claimNew(String workerId) {
        UUID run = fixture.createRun(LG);
        Reply reply = claim(workerId);
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body().path("runId").asText()).isEqualTo(run.toString());
        String instructions = reply.body().path("prompt").path("instructions").asText();
        List<Map<String, Object>> messages = List.of(
                Map.of("role", "system", "content", instructions),
                Map.of("role", "user", "content", "Survey objective: " + reply.body().path("objective").asText()));
        return new Claimed(run, reply.body().path("runToken").asText(), instructions, messages);
    }

    private Reply claim(String workerId) {
        return ExternalWorkerFixture.call(internalServer.localPort(), "POST", "/internal/v1/runs:claim", SECRET, null,
                Map.of("workerId", workerId));
    }

    private Reply chat(Claimed run, String key, List<Map<String, Object>> messages) {
        return chatRaw(run, key, Map.of("model", "gpt-4o-mini", "messages", messages));
    }

    private Reply chatRaw(Claimed run, String key, Map<String, Object> body) {
        return ExternalWorkerFixture.call(internalServer.localPort(), "POST", CHAT_PATH, SECRET, run.token(), body,
                Map.of("Idempotency-Key", key), null);
    }

    private void awaitTurnNotRequested(UUID run) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < until) {
            if (!"REQUESTED".equals(onlyTurnStatus(run))) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("turn still REQUESTED after 15 s");
    }

    private void expireLease(UUID run) {
        jdbc.sql("UPDATE agent_run SET lease_until = clock_timestamp() - interval '1 second' WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).update();
    }

    private String turnStatus(UUID turnId) {
        return jdbc.sql("SELECT status FROM agent_turn WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", turnId).query(String.class).single();
    }

    private String onlyTurnStatus(UUID run) {
        return jdbc.sql("SELECT status FROM agent_turn WHERE merchant_id = :m AND run_id = :run")
                .param("m", fixture.merchant).param("run", run).query(String.class).single();
    }

    private long reservations(UUID run, String status) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM budget_reservation
                WHERE merchant_id = :m AND run_id = :run AND (CAST(:status AS varchar) IS NULL OR status = :status)
                """).param("m", fixture.merchant).param("run", run).param("status", status)
                .query(Long.class).single();
    }

    private long ledgerRows(UUID run) {
        return jdbc.sql("SELECT COUNT(*) FROM usage_ledger WHERE merchant_id = :m AND run_id = :run AND kind = 'MODEL'")
                .param("m", fixture.merchant).param("run", run).query(Long.class).single();
    }

    private int turnsUsed(UUID run) {
        return jdbc.sql("SELECT turns_used FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).query(Integer.class).single();
    }

    private int tokensUsed(UUID run) {
        return jdbc.sql("SELECT tokens_used FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).query(Integer.class).single();
    }

    private String runStatus(UUID run) {
        return jdbc.sql("SELECT status FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).query(String.class).single();
    }

    private String terminalReason(UUID run) {
        return jdbc.sql("SELECT coalesce(terminal_reason, '') FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).query(String.class).single();
    }

    static String toolCallBody() {
        return """
                {"id":"chatcmpl-gw","choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant",
                "content":null,"tool_calls":[{"id":"call_stats","type":"function","function":{"name":"survey_get_stats",
                "arguments":"{\\"revisionId\\":\\"%s\\"}"}}]}}],"usage":{"prompt_tokens":120,"completion_tokens":30}}
                """.formatted(fixture.revision);
    }

    static String finalBody() {
        return """
                {"id":"chatcmpl-gw-final","choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant",
                "content":"{\\"recommendation\\":\\"HOLD\\",\\"summary\\":\\"s\\",\\"evidenceIds\\":[]}"}}],
                "usage":{"prompt_tokens":100,"completion_tokens":20}}
                """;
    }

    private static String jdbcUrl() {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=craftpilot_app,public";
    }
}
