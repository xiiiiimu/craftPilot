package com.craftpilot;

import static com.craftpilot.ExternalWorkerFixture.call;
import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.ExternalWorkerFixture.Reply;
import com.craftpilot.runtime.external.InternalServer;
import com.craftpilot.runtime.external.RunTokenClaims;
import com.craftpilot.runtime.external.RunTokenService;
import com.craftpilot.runtime.worker.RunWorker;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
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
 * S1-2 (contract sections 2-3): claiming {@code launch-research-lg} runs from the management port, the run token,
 * heartbeat and abandon, and the claim split between the Java worker and external workers.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class ExternalWorkerClaimTest {
    static final String LG = "launch-research-lg";
    static final String R3 = "launch-research-r3";
    static final String SUPERVISE = "launch-supervise-r4";
    static final String SECRET = "worker-secret-" + UUID.randomUUID() + UUID.randomUUID();
    static final String TOKEN_KEY = "run-token-key-" + UUID.randomUUID() + UUID.randomUUID();
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-external-claim";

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
    static void configuration(DynamicPropertyRegistry config) {
        config.add("CRAFTPILOT_JDBC_URL", ExternalWorkerClaimTest::jdbcUrl);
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
        config.add("craftpilot.chat.base-url", () -> "http://127.0.0.1:9");
        config.add("craftpilot.chat.api-key", () -> "test-chat-key");
        config.add("craftpilot.outbox.dispatch-enabled", () -> "false");
        config.add("craftpilot.runtime.worker-enabled", () -> "false");
        config.add("craftpilot.internal.enabled", () -> "true");
        config.add("craftpilot.internal.port", () -> "0");
        config.add("craftpilot.internal.worker-secret", () -> SECRET);
        config.add("craftpilot.internal.run-token-key", () -> TOKEN_KEY);
    }

    @Autowired JdbcClient jdbc;
    @Autowired RunWorker worker;
    @Autowired InternalServer internalServer;
    @Autowired RunTokenService tokens;
    @LocalServerPort int mainPort;

    static ExternalWorkerFixture fixture;

    @BeforeAll
    static void fixtures(@Autowired JdbcClient jdbc, @Autowired PasswordEncoder encoder,
                         @Autowired MinioClient minio, @Autowired TestRestTemplate rest) throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        fixture = ExternalWorkerFixture.create(jdbc, encoder, rest);
    }

    /** Claims are global: end whatever an earlier test left claimable so each test sees only its own runs. */
    @BeforeEach
    void endLeftoverRuns() {
        jdbc.sql("""
                UPDATE agent_run SET status = 'CANCELLED', updated_at = clock_timestamp()
                WHERE merchant_id = :m AND status IN ('QUEUED','RUNNING','RECOVERING','CANCEL_REQUESTED')
                """).param("m", fixture.merchant).update();
    }

    // ------------------------------------------------------------------ claim split

    @Test
    void javaWorkerDoesNotClaimQueuedLgRuns() {
        UUID run = fixture.createRun(LG);

        assertThat(worker.claimAndRun(1)).isZero();

        assertThat(status(run)).isEqualTo("QUEUED");
        assertThat(epoch(run)).isZero();
    }

    @Test
    void javaWorkerDoesNotClaimAnLgRunWhoseLeaseExpired() {
        UUID run = fixture.createRun(LG);
        assertThat(claim("lg-a").status()).isEqualTo(200);
        jdbc.sql("UPDATE agent_run SET lease_until = clock_timestamp() - interval '1 minute' WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).update();

        assertThat(worker.claimAndRun(1)).isZero();

        assertThat(status(run)).isEqualTo("RUNNING");
        assertThat(epoch(run)).isEqualTo(1);
    }

    @Test
    void externalClaimNeverTakesR3OrSuperviseRuns() {
        UUID r3 = fixture.createRun(R3);
        UUID supervise = fixture.createRun(SUPERVISE);

        assertThat(claim("lg-a").status()).isEqualTo(204);

        assertThat(status(r3)).isEqualTo("QUEUED");
        assertThat(status(supervise)).isEqualTo("QUEUED");
        assertThat(epoch(r3)).isZero();
        assertThat(epoch(supervise)).isZero();
    }

    @Test
    void javaWorkerStillClaimsR3Runs() {
        UUID r3 = fixture.createRun(R3);

        assertThat(worker.claimOnePublic().runId()).isEqualTo(r3);
    }

    @Test
    void concurrentExternalClaimsHandOutARunOnlyOnce() throws Exception {
        UUID run = fixture.createRun(LG);
        int workers = 6;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        try {
            List<Future<Reply>> replies = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                String workerId = "lg-" + i;
                replies.add(pool.submit(() -> {
                    start.await();
                    return claim(workerId);
                }));
            }
            start.countDown();
            List<Reply> granted = new ArrayList<>();
            for (Future<Reply> reply : replies) {
                Reply r = reply.get();
                assertThat(r.status()).isIn(200, 204);
                if (r.status() == 200) {
                    granted.add(r);
                }
            }
            assertThat(granted).hasSize(1);
            assertThat(granted.get(0).body().path("runId").asText()).isEqualTo(run.toString());
            assertThat(granted.get(0).body().path("leaseEpoch").asLong()).isEqualTo(1);
            assertThat(epoch(run)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void claimHandsOutTheRunContext() {
        UUID run = fixture.createRun(LG);

        Reply reply = claim("lg-a");

        assertThat(reply.status()).isEqualTo(200);
        JsonNode body = reply.body();
        assertThat(body.path("runId").asText()).isEqualTo(run.toString());
        assertThat(body.path("resumed").asBoolean()).isFalse();
        assertThat(body.path("objective").asText()).isEqualTo("Decide whether to produce");
        assertThat(body.path("revisionIds").get(0).asText()).isEqualTo(fixture.revision.toString());
        assertThat(body.path("prompt").path("specId").asText()).isEqualTo("research-agent-r3");
        assertThat(body.path("prompt").path("version").asText()).isEqualTo("2");
        assertThat(body.path("prompt").path("instructions").asText()).isNotBlank();
        assertThat(body.path("limits").path("maxTurns").asInt()).isPositive();
        assertThat(body.path("limits").path("leaseSeconds").asInt()).isEqualTo(30);
        assertThat(status(run)).isEqualTo("RUNNING");
        assertThat(owner(run)).isEqualTo("lg-a");

        RunTokenClaims claims = tokens.verify(body.path("runToken").asText());
        assertThat(claims.runId()).isEqualTo(run);
        assertThat(claims.merchantId()).isEqualTo(fixture.merchant);
        assertThat(claims.leaseEpoch()).isEqualTo(1);
        assertThat(claims.workerId()).isEqualTo("lg-a");
        assertThat(claims.taskId()).isNotNull();
    }

    @Test
    void claimHandsOutTheJavaLoopTaskMessage() {
        UUID run = fixture.createRun(LG);

        JsonNode body = claim("lg-a").body();

        assertThat(body.path("taskMessage").asText())
                .startsWith("Survey " + fixture.surveyId + " objective: Decide whether to produce")
                .contains("Authorized revisions: [" + fixture.revision + "]")
                .contains("Active evidence count: ")
                .endsWith("Cite only verified evidence IDs.");
        assertThat(run).isNotNull();
    }

    @Test
    void runPastItsDeadlineFailsAtClaimInsteadOfBeingHandedOut() {
        UUID run = fixture.createRun(LG);
        jdbc.sql("""
                UPDATE agent_run SET execution_deadline = clock_timestamp() - interval '1 minute'
                WHERE merchant_id = :m AND id = :id
                """).param("m", fixture.merchant).param("id", run).update();

        assertThat(claim("lg-a").status()).isEqualTo(204);

        assertThat(status(run)).isEqualTo("FAILED");
        assertThat(terminalReason(run)).isEqualTo("DEADLINE");
        assertThat(ticketStatus(run)).isEqualTo("FAILED");
    }

    // ------------------------------------------------------------------ token and heartbeat

    @Test
    void heartbeatRenewsTheLeaseAndReissuesAWorkingToken() {
        UUID run = fixture.createRun(LG);
        String first = claim("lg-a").body().path("runToken").asText();

        Reply renewed = heartbeat(run, first);
        assertThat(renewed.status()).isEqualTo(200);
        String second = renewed.body().path("runToken").asText();
        assertThat(second).isNotEqualTo(first);
        assertThat(renewed.body().path("leaseUntil").asText()).isNotBlank();

        assertThat(heartbeat(run, second).status()).isEqualTo(200);
    }

    @Test
    void heartbeatWithAWrongEpochIsFenced() {
        UUID run = fixture.createRun(LG);
        RunTokenClaims claims = tokens.verify(claim("lg-a").body().path("runToken").asText());
        String staleEpoch = tokens.issue(new RunTokenClaims(claims.merchantId(), claims.runId(), claims.surveyId(),
                claims.ticketId(), claims.taskId(), claims.leaseEpoch() - 1, claims.workerId(), claims.exp(),
                claims.revisionIds()));

        Reply reply = heartbeat(run, staleEpoch);

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.code()).isEqualTo("LEASE_FENCE");
    }

    @Test
    void expiredTamperedForeignOrMissingTokensAreRejectedWith401() {
        UUID run = fixture.createRun(LG);
        String token = claim("lg-a").body().path("runToken").asText();
        RunTokenClaims claims = tokens.verify(token);
        String expired = tokens.issue(new RunTokenClaims(claims.merchantId(), claims.runId(), claims.surveyId(),
                claims.ticketId(), claims.taskId(), claims.leaseEpoch(), claims.workerId(),
                Instant.now().minusSeconds(1).toEpochMilli(), claims.revisionIds()));
        // Flip a signature character that always changes the decoded HMAC. The final base64url digit can leave
        // unused bits; flipping only that digit sometimes leaves the same 32 bytes and the token still verifies.
        int sigStart = token.lastIndexOf('.') + 1;
        char firstSig = token.charAt(sigStart);
        String tampered = token.substring(0, sigStart) + (firstSig == 'A' ? 'B' : 'A') + token.substring(sigStart + 1);
        String foreignKey = new RunTokenService("another-key-" + UUID.randomUUID() + UUID.randomUUID())
                .issue(claims);

        for (String bad : new String[] {expired, tampered, foreignKey, "v1.garbage", null}) {
            Reply reply = heartbeat(run, bad);
            assertThat(reply.status()).as("token %s", bad == null ? "missing" : "bad").isEqualTo(401);
            assertThat(reply.code()).isEqualTo("RUN_TOKEN_INVALID");
        }
    }

    @Test
    void tokenForAnotherRunIsRejected() {
        UUID first = fixture.createRun(LG);
        String token = claim("lg-a").body().path("runToken").asText();
        UUID second = fixture.createRun(LG);

        Reply reply = heartbeat(second, token);

        assertThat(reply.status()).isEqualTo(401);
        assertThat(reply.code()).isEqualTo("RUN_TOKEN_INVALID");
        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void oldTokenIsFencedOnceAnotherWorkerTookTheRunOver() {
        UUID run = fixture.createRun(LG);
        String tokenA = claim("lg-a").body().path("runToken").asText();
        String renewedA = heartbeat(run, tokenA).body().path("runToken").asText();
        expireLease(run);
        Reply takeover = claim("lg-b");
        assertThat(takeover.status()).isEqualTo(200);
        assertThat(takeover.body().path("leaseEpoch").asLong()).isEqualTo(2);

        Reply stale = heartbeat(run, renewedA);
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.code()).isEqualTo("LEASE_FENCE");
        assertThat(heartbeat(run, takeover.body().path("runToken").asText()).status()).isEqualTo(200);
    }

    @Test
    void afterMerchantCancelHeartbeatReportsItAndJavaFinishesTheCancellation() {
        UUID run = fixture.createRun(LG);
        String token = claim("lg-a").body().path("runToken").asText();

        fixture.cancelRun(run);
        Reply reply = heartbeat(run, token);

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.code()).isEqualTo("RUN_CANCELLED");
        assertThat(claim("lg-b").status()).as("external workers never take a cancel").isEqualTo(204);
        assertThat(worker.claimAndRun(1)).isEqualTo(1);
        assertThat(status(run)).isEqualTo("CANCELLED");
    }

    // ------------------------------------------------------------------ abandon

    @Test
    void abandonedRunIsRecoveredByAnotherExternalWorker() {
        UUID run = fixture.createRun(LG);
        String token = claim("lg-a").body().path("runToken").asText();

        Reply abandoned = call(internalServer.localPort(), "POST", "/internal/v1/runs/" + run + "/abandon", SECRET,
                token, Map.of("reason", "SHUTDOWN"));
        assertThat(abandoned.status()).isEqualTo(204);
        assertThat(status(run)).as("abandon does not change the status").isEqualTo("RUNNING");
        assertThat(eventCount(run, "WORKER_ABANDONED")).isEqualTo(1);

        Reply recovered = claim("lg-b");
        assertThat(recovered.status()).isEqualTo(200);
        assertThat(recovered.body().path("runId").asText()).isEqualTo(run.toString());
        assertThat(recovered.body().path("resumed").asBoolean()).isTrue();
        assertThat(recovered.body().path("leaseEpoch").asLong()).isEqualTo(2);
        assertThat(status(run)).isEqualTo("RECOVERING");
        assertThat(owner(run)).isEqualTo("lg-b");
        assertThat(heartbeat(run, token).code()).as("the abandoning worker is fenced").isEqualTo("LEASE_FENCE");
    }

    // ------------------------------------------------------------------ management port and service credential

    @Test
    void internalEndpointsOnlyAnswerOnTheManagementPortWithTheServiceCredential() {
        int internal = internalServer.localPort();
        assertThat(internal).isPositive().isNotEqualTo(mainPort);

        assertThat(call(mainPort, "POST", "/internal/v1/runs:claim", SECRET, null, Map.of("workerId", "lg-a"))
                .status()).as("internal path on the main port").isEqualTo(404);
        assertThat(call(internal, "GET", "/actuator/health", null, null, null).status())
                .as("non-internal path on the management port").isEqualTo(404);
        assertThat(call(internal, "GET", "/api/v1/me", SECRET, null, null).status()).isEqualTo(404);

        Reply noCredential = call(internal, "POST", "/internal/v1/runs:claim", null, null, Map.of("workerId", "lg-a"));
        assertThat(noCredential.status()).isEqualTo(401);
        Reply wrongCredential = call(internal, "POST", "/internal/v1/runs:claim", SECRET + "x", null,
                Map.of("workerId", "lg-a"));
        assertThat(wrongCredential.status()).isEqualTo(401);
        assertThat(wrongCredential.code()).isEqualTo("UNAUTHENTICATED");
    }

    @Test
    void invalidWorkerIdIsRejected() {
        assertThat(call(internalServer.localPort(), "POST", "/internal/v1/runs:claim", SECRET, null,
                Map.of("workerId", "")).status()).isEqualTo(422);
        assertThat(call(internalServer.localPort(), "POST", "/internal/v1/runs:claim", SECRET, null,
                Map.of("workerId", "x".repeat(81))).status()).isEqualTo(422);
    }

    // ------------------------------------------------------------------ helpers

    private Reply claim(String workerId) {
        return call(internalServer.localPort(), "POST", "/internal/v1/runs:claim", SECRET, null,
                Map.of("workerId", workerId));
    }

    private Reply heartbeat(UUID run, String token) {
        return call(internalServer.localPort(), "POST", "/internal/v1/runs/" + run + "/heartbeat", SECRET, token,
                null);
    }

    private void expireLease(UUID run) {
        jdbc.sql("UPDATE agent_run SET lease_until = clock_timestamp() - interval '1 second' WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).update();
    }

    private String status(UUID run) {
        return jdbc.sql("SELECT status FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).query(String.class).single();
    }

    private long epoch(UUID run) {
        return jdbc.sql("SELECT lease_epoch FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).query(Long.class).single();
    }

    private String owner(UUID run) {
        return jdbc.sql("SELECT lease_owner FROM agent_run WHERE merchant_id = :m AND id = :id")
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

    private long eventCount(UUID run, String type) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM runtime_event WHERE merchant_id = :m AND run_id = :id AND event_type = :type
                """).param("m", fixture.merchant).param("id", run).param("type", type).query(Long.class).single();
    }

    private static String jdbcUrl() {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=craftpilot_app,public";
    }
}
