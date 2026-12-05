package com.craftpilot;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.runtime.worker.RunWorker;
import com.sun.net.httpserver.HttpServer;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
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

/**
 * The Java loop fails a run only while it still holds the lease epoch it was started with, like the external
 * gateway: a worker whose run was taken over during a model call must not fail the run for the worker that now
 * owns it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class AgentLoopFailFencingTest {
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-fail-fencing";

    /** When set, the chat stub hands the running run to another worker before it answers 500. */
    static final AtomicBoolean TAKE_OVER_DURING_CALL = new AtomicBoolean();
    static volatile JdbcClient stubJdbc;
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
            if (TAKE_OVER_DURING_CALL.get()) {
                stubJdbc.sql("""
                        UPDATE agent_run SET lease_epoch = lease_epoch + 1, lease_owner = 'another-worker',
                               status = 'RECOVERING', lease_until = clock_timestamp() + interval '60 seconds'
                        WHERE merchant_id = :m AND status IN ('RUNNING','RECOVERING')
                        """).param("m", fixture.merchant).update();
            }
            byte[] bytes = "{\"error\":\"boom\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        chatStub.start();
        config.add("CRAFTPILOT_JDBC_URL", AgentLoopFailFencingTest::jdbcUrl);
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
        config.add("craftpilot.outbox.dispatch-enabled", () -> "false");
        config.add("craftpilot.runtime.worker-enabled", () -> "false");
    }

    @AfterAll
    static void stopStub() {
        chatStub.stop(0);
    }

    @Autowired JdbcClient jdbc;
    @Autowired RunWorker worker;

    static ExternalWorkerFixture fixture;

    @BeforeAll
    static void fixtures(@Autowired JdbcClient jdbc, @Autowired PasswordEncoder encoder,
                         @Autowired MinioClient minio, @Autowired TestRestTemplate rest) throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        fixture = ExternalWorkerFixture.create(jdbc, encoder, rest);
        stubJdbc = jdbc;
    }

    @BeforeEach
    void endLeftoverRuns() {
        jdbc.sql("""
                UPDATE agent_run SET status = 'CANCELLED', updated_at = clock_timestamp()
                WHERE merchant_id = :m AND status IN ('QUEUED','RUNNING','RECOVERING','CANCEL_REQUESTED')
                """).param("m", fixture.merchant).update();
        TAKE_OVER_DURING_CALL.set(false);
    }

    @Test
    void modelFailureAfterATakeoverDoesNotFailTheNewOwnersRun() {
        UUID run = fixture.createRun("launch-research-r3");
        TAKE_OVER_DURING_CALL.set(true);

        assertThat(worker.claimAndRun(1)).isEqualTo(1);

        assertThat(value(run, "status")).isEqualTo("RECOVERING");
        assertThat(value(run, "lease_owner")).isEqualTo("another-worker");
        assertThat(value(run, "coalesce(terminal_reason, '')")).isEmpty();
        assertThat(ticketStatus(run)).isNotEqualTo("FAILED");
        assertThat(events(run, "RUN_FAILED")).isZero();
    }

    @Test
    void modelFailureWhileStillOwningTheLeaseFailsTheRunAsBefore() {
        UUID run = fixture.createRun("launch-research-r3");

        assertThat(worker.claimAndRun(1)).isEqualTo(1);

        assertThat(value(run, "status")).isEqualTo("FAILED");
        assertThat(value(run, "terminal_reason")).isEqualTo("MODEL_ApiFailure");
        assertThat(ticketStatus(run)).isEqualTo("FAILED");
        assertThat(events(run, "RUN_FAILED")).isEqualTo(1);
    }

    private String value(UUID run, String column) {
        return jdbc.sql("SELECT " + column + " FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).query(String.class).single();
    }

    private String ticketStatus(UUID run) {
        return jdbc.sql("""
                SELECT t.status FROM ticket t JOIN agent_run r ON r.merchant_id = t.merchant_id AND r.ticket_id = t.id
                WHERE r.merchant_id = :m AND r.id = :id
                """).param("m", fixture.merchant).param("id", run).query(String.class).single();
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
