package com.craftpilot;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.ExternalWorkerFixture.Reply;
import com.craftpilot.runtime.external.InternalServer;
import com.craftpilot.runtime.external.RunTokenService;
import com.craftpilot.runtime.ledger.BudgetService;
import com.craftpilot.runtime.worker.RunWorker;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * A worker process that dies in the middle of a model call leaves its turn REQUESTED and its reservation HELD:
 * nobody will settle or release them. When the run is claimed again as RECOVERING (Java worker or external worker),
 * the claim marks those turns ABANDONED, the HELD reservations UNKNOWN, gives the reserved tokens and cost back to
 * the run and records an ORPHANS_RECOVERED event. A call that was in fact still running in a live thread settles
 * late against its UNKNOWN reservation and is still ledgered (contract 2.5 rule 3).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class OrphanReservationRecoveryTest {
    static final String SECRET = "worker-secret-" + UUID.randomUUID() + UUID.randomUUID();
    static final String TOKEN_KEY = "run-token-key-" + UUID.randomUUID() + UUID.randomUUID();
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-orphans";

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
        config.add("CRAFTPILOT_JDBC_URL", OrphanReservationRecoveryTest::jdbcUrl);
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
    @Autowired BudgetService budget;
    @Autowired TransactionTemplate tx;
    @Autowired InternalServer internalServer;
    @Autowired RunTokenService tokens;

    static ExternalWorkerFixture fixture;

    @BeforeAll
    static void fixtures(@Autowired JdbcClient jdbc, @Autowired PasswordEncoder encoder,
                         @Autowired MinioClient minio, @Autowired TestRestTemplate rest) throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        fixture = ExternalWorkerFixture.create(jdbc, encoder, rest);
    }

    @BeforeEach
    void endLeftoverRuns() {
        jdbc.sql("""
                UPDATE agent_run SET status = 'CANCELLED', updated_at = clock_timestamp()
                WHERE merchant_id = :m AND status IN ('QUEUED','RUNNING','RECOVERING','CANCEL_REQUESTED')
                """).param("m", fixture.merchant).update();
    }

    @Test
    void javaWorkerRecoveringARunCleansUpTheCrashedCall() {
        UUID run = fixture.createRun("launch-research-r3");
        RunWorker.Claim first = worker.claimOnePublic();
        assertThat(first.runId()).isEqualTo(run);
        Spend before = spend(run);
        Crashed crashed = crashMidCall(run, task(run));
        assertThat(spend(run).tokens()).isEqualTo(before.tokens() + 900);

        expireLease(run);
        RunWorker.Claim recovered = worker.claimOnePublic();

        assertThat(recovered.runId()).isEqualTo(run);
        assertThat(recovered.status()).isEqualTo("RECOVERING");
        assertCleanedUp(run, crashed, before);
    }

    @Test
    void externalWorkerRecoveringARunCleansUpTheCrashedCall() {
        UUID run = fixture.createRun("launch-research-lg");
        Reply first = claim("lg-a");
        assertThat(first.status()).isEqualTo(200);
        UUID task = tokens.verify(first.body().path("runToken").asText()).taskId();
        Spend before = spend(run);
        Crashed crashed = crashMidCall(run, task);

        expireLease(run);
        Reply recovered = claim("lg-b");

        assertThat(recovered.status()).isEqualTo(200);
        assertThat(recovered.body().path("resumed").asBoolean()).isTrue();
        assertCleanedUp(run, crashed, before);
    }

    @Test
    void firstClaimOfAQueuedRunAndCommittedTurnsAreLeftAlone() {
        UUID run = fixture.createRun("launch-research-lg");
        assertThat(claim("lg-a").status()).isEqualTo(200);

        assertThat(events(run, "ORPHANS_RECOVERED")).isZero();
        UUID task = task(run);
        Crashed done = crashMidCall(run, task);
        jdbc.sql("UPDATE agent_turn SET status = 'RESPONSE_COMMITTED' WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", done.turnId()).update();
        tx.executeWithoutResult(s -> budget.release(fixture.merchant, done.reservationId(), run));
        expireLease(run);
        assertThat(claim("lg-b").status()).isEqualTo(200);

        assertThat(turnStatus(done.turnId())).isEqualTo("RESPONSE_COMMITTED");
        assertThat(reservationStatus(done.reservationId())).isEqualTo("RELEASED");
        assertThat(events(run, "ORPHANS_RECOVERED")).as("nothing to recover").isZero();
    }

    @Test
    void aCallThatWasStillRunningSettlesLateAndIsStillLedgered() {
        UUID run = fixture.createRun("launch-research-lg");
        assertThat(claim("lg-a").status()).isEqualTo(200);
        Spend before = spend(run);
        Crashed crashed = crashMidCall(run, task(run));
        expireLease(run);
        assertThat(claim("lg-b").status()).isEqualTo(200);
        assertThat(reservationStatus(crashed.reservationId())).isEqualTo("UNKNOWN");

        UUID modelCall = modelCall();
        tx.executeWithoutResult(s -> budget.settleModel(fixture.merchant, crashed.reservationId(), run, modelCall,
                100, 50, new BigDecimal("0.000300"), "EXACT", "req_late_" + UUID.randomUUID()));

        assertThat(reservationStatus(crashed.reservationId())).isEqualTo("SETTLED");
        assertThat(spend(run).tokens()).as("actual usage charged once").isEqualTo(before.tokens() + 150);
        assertThat(spend(run).cost()).isEqualByComparingTo(before.cost().add(new BigDecimal("0.000300")));
        assertThat(jdbc.sql("SELECT COUNT(*) FROM usage_ledger WHERE merchant_id = :m AND run_id = :run")
                .param("m", fixture.merchant).param("run", run).query(Long.class).single()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ helpers

    record Crashed(UUID turnId, UUID reservationId) {}

    record Spend(int tokens, BigDecimal cost) {}

    /** What a worker leaves behind when its process dies while the model call is in flight. */
    private Crashed crashMidCall(UUID run, UUID task) {
        UUID reservation = tx.execute(s -> budget.reserveTurn(fixture.merchant, fixture.surveyId, run, 900,
                new BigDecimal("0.001000")));
        UUID turn = UUID.randomUUID();
        int turnNo = jdbc.sql("SELECT COALESCE(MAX(turn_no),0)+1 FROM agent_turn WHERE merchant_id = :m AND run_id = :run")
                .param("m", fixture.merchant).param("run", run).query(Integer.class).single();
        jdbc.sql("""
                INSERT INTO agent_turn (merchant_id, id, survey_id, run_id, task_id, turn_no, status)
                VALUES (:m, :id, :s, :run, :task, :n, 'REQUESTED')
                """).param("m", fixture.merchant).param("id", turn).param("s", fixture.surveyId).param("run", run)
                .param("task", task).param("n", turnNo).update();
        return new Crashed(turn, reservation);
    }

    private void assertCleanedUp(UUID run, Crashed crashed, Spend before) {
        assertThat(turnStatus(crashed.turnId())).isEqualTo("ABANDONED");
        assertThat(reservationStatus(crashed.reservationId())).isEqualTo("UNKNOWN");
        Spend after = spend(run);
        assertThat(after.tokens()).as("reserved tokens given back").isEqualTo(before.tokens());
        assertThat(after.cost()).isEqualByComparingTo(before.cost());
        assertThat(events(run, "ORPHANS_RECOVERED")).isEqualTo(1);
        Map<String, Object> event = jdbc.sql("""
                SELECT payload_json ->> 'turns' AS turns, payload_json ->> 'reservations' AS reservations,
                       payload_json ->> 'tokens' AS tokens
                FROM runtime_event WHERE merchant_id = :m AND run_id = :run AND event_type = 'ORPHANS_RECOVERED'
                """).param("m", fixture.merchant).param("run", run).query().singleRow();
        assertThat(event.get("turns")).isEqualTo("1");
        assertThat(event.get("reservations")).isEqualTo("1");
        assertThat(event.get("tokens")).isEqualTo("900");
    }

    private UUID task(UUID run) {
        return jdbc.sql("""
                SELECT id FROM agent_task WHERE merchant_id = :m AND run_id = :run AND logical_key = 'research-main'
                """).param("m", fixture.merchant).param("run", run).query(UUID.class).optional().orElseGet(() -> {
                    UUID id = UUID.randomUUID();
                    jdbc.sql("""
                            INSERT INTO agent_task
                            (merchant_id, id, survey_id, run_id, logical_key, node_id, agent_spec_id, status, started_at)
                            VALUES (:m, :id, :s, :run, 'research-main', 'research', 'research-agent-r3', 'RUNNING',
                                    clock_timestamp())
                            """).param("m", fixture.merchant).param("id", id).param("s", fixture.surveyId)
                            .param("run", run).update();
                    return id;
                });
    }

    private UUID modelCall() {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO model_call_attempt (merchant_id, id, provider, model_name, purpose, request_hash, status)
                VALUES (:m, :id, 'openai-compatible', 'gpt-4o-mini', 'agent_chat', 'h', 'SUCCEEDED')
                """).param("m", fixture.merchant).param("id", id).update();
        return id;
    }

    private Reply claim(String workerId) {
        return ExternalWorkerFixture.call(internalServer.localPort(), "POST", "/internal/v1/runs:claim", SECRET, null,
                Map.of("workerId", workerId));
    }

    private void expireLease(UUID run) {
        jdbc.sql("UPDATE agent_run SET lease_until = clock_timestamp() - interval '1 second' WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).update();
    }

    private Spend spend(UUID run) {
        return jdbc.sql("SELECT tokens_used, cost_used_usd FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run)
                .query((rs, i) -> new Spend(rs.getInt(1), rs.getBigDecimal(2))).single();
    }

    private String turnStatus(UUID turn) {
        return jdbc.sql("SELECT status FROM agent_turn WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", turn).query(String.class).single();
    }

    private String reservationStatus(UUID reservation) {
        return jdbc.sql("SELECT status FROM budget_reservation WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", reservation).query(String.class).single();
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
