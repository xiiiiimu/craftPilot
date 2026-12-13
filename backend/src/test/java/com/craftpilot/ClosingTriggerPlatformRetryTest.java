package com.craftpilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.runtime.platform.AgentPlatformClient;
import com.craftpilot.runtime.trigger.TriggerService;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

/**
 * Closing auto-trigger: when the agent platform is unreachable, record DEFERRED and retry with backoff
 * until {@code closing_deadline_at}; at most one SURVEY_CLOSING ticket per survey.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class ClosingTriggerPlatformRetryTest {
    static final String PLATFORM = "agent-platform";
    static final String SECRET = "worker-secret-" + UUID.randomUUID() + UUID.randomUUID();
    static final String TOKEN_KEY = "run-token-key-" + UUID.randomUUID() + UUID.randomUUID();
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-closing-retry";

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
        config.add("CRAFTPILOT_JDBC_URL", () -> POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=craftpilot_app,public");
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
        config.add("craftpilot.agent-platform.secret", () -> "agent-api-secret-" + UUID.randomUUID());
        config.add("craftpilot.runtime.default-research-workflow", () -> PLATFORM);
        config.add("craftpilot.runtime.closing-trigger-retry-base-ms", () -> "1");
        config.add("craftpilot.runtime.closing-trigger-retry-cap-ms", () -> "1");
        config.add("craftpilot.runtime.closing-trigger-scan-interval-ms", () -> "60000");
    }

    @MockitoBean AgentPlatformClient platform;
    @Autowired JdbcClient jdbc;
    @Autowired TestRestTemplate rest;
    @Autowired TriggerService triggers;

    static ExternalWorkerFixture fixture;

    @BeforeAll
    static void fixtures(@Autowired JdbcClient jdbc, @Autowired PasswordEncoder encoder,
                         @Autowired MinioClient minio, @Autowired TestRestTemplate rest) throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        fixture = ExternalWorkerFixture.create(jdbc, encoder, rest);
    }

    @BeforeEach
    void resetPlatform() {
        reset(platform);
        when(platform.create(any())).thenAnswer(call -> {
            AgentPlatformClient.CreateRequest request = call.getArgument(0);
            return new AgentPlatformClient.Created(request.ticketId(), request.runId(), "QUEUED", true);
        });
    }

    @Test
    void closingDefersWhenPlatformUnavailableThenRetryCreatesOneTicket() {
        UUID survey = newSurvey("ClosingRetryOk");
        AtomicInteger creates = new AtomicInteger();
        reset(platform);
        when(platform.create(any())).thenAnswer(call -> {
            if (creates.getAndIncrement() == 0) {
                throw ApiFailure.unavailable("AGENT_PLATFORM_UNAVAILABLE", "Agent platform is unavailable");
            }
            AgentPlatformClient.CreateRequest request = call.getArgument(0);
            return new AgentPlatformClient.Created(request.ticketId(), request.runId(), "QUEUED", true);
        });

        closeSurvey(survey);

        assertThat(closingTicketCount(survey)).isZero();
        assertThat(latestDisposition(survey)).isEqualTo("DEFERRED");
        assertThat(latestReason(survey)).isEqualTo("AGENT_PLATFORM_UNAVAILABLE");
        assertThat(jdbc.sql("""
                SELECT status FROM subscription WHERE merchant_id = :m AND survey_id = :s
                """).param("m", fixture.merchant).param("s", survey).query(String.class).single())
                .isEqualTo("REVOKED");

        sleepBriefly();
        assertThat(triggers.scanDeferredClosingTriggers(10)).isGreaterThanOrEqualTo(1);
        assertThat(closingTicketCount(survey)).isEqualTo(1L);
        assertThat(latestDisposition(survey)).isEqualTo("ACCEPTED");
        verify(platform, times(2)).create(any());

        assertThat(triggers.scanDeferredClosingTriggers(10)).isZero();
        assertThat(triggers.triggerSurveyClosing(fixture.merchant, survey, owner())).isNotNull();
        assertThat(closingTicketCount(survey)).isEqualTo(1L);
        assertThat(latestDisposition(survey)).isEqualTo("DEDUPED");
        verify(platform, times(2)).create(any());
    }

    @Test
    void closingWithoutSubscriptionNeverEntersDeferredRetry() {
        UUID survey = newSurvey("ClosingNoSub");
        jdbc.sql("""
                UPDATE subscription SET status = 'REVOKED'
                WHERE merchant_id = :m AND survey_id = :s
                """).param("m", fixture.merchant).param("s", survey).update();
        reset(platform);
        when(platform.create(any())).thenThrow(
                ApiFailure.unavailable("AGENT_PLATFORM_UNAVAILABLE", "Agent platform is unavailable"));

        closeSurvey(survey);

        assertThat(closingTicketCount(survey)).isZero();
        assertThat(latestDisposition(survey)).isEqualTo("NO_SUBSCRIPTION");
        assertThat(latestReason(survey)).isEqualTo("NO_ACTIVE_SUBSCRIPTION");
        sleepBriefly();
        assertThat(triggers.scanDeferredClosingTriggers(10)).isZero();
        assertThat(closingTicketCount(survey)).isZero();
        assertThat(latestDisposition(survey)).isEqualTo("NO_SUBSCRIPTION");
        verify(platform, times(0)).create(any());
    }

    @Test
    void closingStopsRetryingAfterDeadlineAndRecordsWindowClosed() {
        UUID survey = newSurvey("ClosingRetryExpired");
        reset(platform);
        when(platform.create(any())).thenThrow(
                ApiFailure.unavailable("AGENT_PLATFORM_UNAVAILABLE", "Agent platform is unavailable"));

        closeSurvey(survey);
        assertThat(closingTicketCount(survey)).isZero();
        assertThat(latestReason(survey)).isEqualTo("AGENT_PLATFORM_UNAVAILABLE");

        jdbc.sql("""
                UPDATE survey_session
                SET closing_deadline_at = clock_timestamp() - interval '1 second'
                WHERE merchant_id = :m AND id = :id
                """).param("m", fixture.merchant).param("id", survey).update();

        assertThat(triggers.scanDeferredClosingTriggers(10)).isGreaterThanOrEqualTo(1);
        assertThat(closingTicketCount(survey)).isZero();
        assertThat(latestReason(survey)).isEqualTo("SURVEY_WINDOW_CLOSED");
        assertThat(latestDisposition(survey)).isEqualTo("EXPIRED");

        long unavailableRows = jdbc.sql("""
                SELECT COUNT(*) FROM trigger_evaluation te
                JOIN source_event e ON e.merchant_id = te.merchant_id AND e.id = te.source_event_id
                WHERE te.merchant_id = :m AND te.survey_id = :s
                  AND e.source_type = 'SURVEY_CLOSING'
                  AND te.reason_code = 'AGENT_PLATFORM_UNAVAILABLE'
                """).param("m", fixture.merchant).param("s", survey).query(Long.class).single();
        assertThat(triggers.scanDeferredClosingTriggers(10)).isZero();
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM trigger_evaluation te
                JOIN source_event e ON e.merchant_id = te.merchant_id AND e.id = te.source_event_id
                WHERE te.merchant_id = :m AND te.survey_id = :s
                  AND e.source_type = 'SURVEY_CLOSING'
                  AND te.reason_code = 'AGENT_PLATFORM_UNAVAILABLE'
                """).param("m", fixture.merchant).param("s", survey).query(Long.class).single())
                .isEqualTo(unavailableRows);
        assertThat(closingTicketCount(survey)).isZero();
    }

    private UUID newSurvey(String groupName) {
        UUID group = id(post("/merchants/" + fixture.merchant + "/groups", Map.of("name", groupName)));
        return id(post("/merchants/" + fixture.merchant + "/groups/" + group + "/surveys",
                Map.of("revisionIds", List.of(fixture.revision))));
    }

    private void closeSurvey(UUID survey) {
        HttpHeaders headers = headers();
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        var closed = rest.exchange("/api/v1/merchants/" + fixture.merchant + "/surveys/" + survey + "/close",
                HttpMethod.POST, new HttpEntity<>(null, headers), JsonNode.class);
        assertThat(closed.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private long closingTicketCount(UUID survey) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM ticket t
                JOIN source_event e ON e.merchant_id = t.merchant_id AND e.id = t.source_event_id
                WHERE t.merchant_id = :m AND t.survey_id = :s AND e.source_type = 'SURVEY_CLOSING'
                """).param("m", fixture.merchant).param("s", survey).query(Long.class).single();
    }

    private String latestReason(UUID survey) {
        return jdbc.sql("""
                SELECT reason_code FROM trigger_evaluation
                WHERE merchant_id = :m AND survey_id = :s
                ORDER BY created_at DESC LIMIT 1
                """).param("m", fixture.merchant).param("s", survey).query(String.class).single();
    }

    private String latestDisposition(UUID survey) {
        return jdbc.sql("""
                SELECT disposition FROM trigger_evaluation
                WHERE merchant_id = :m AND survey_id = :s
                ORDER BY created_at DESC LIMIT 1
                """).param("m", fixture.merchant).param("s", survey).query(String.class).single();
    }

    private UUID owner() {
        return jdbc.sql("SELECT principal_id FROM merchant_member WHERE merchant_id = :m AND role_code = 'OWNER'")
                .param("m", fixture.merchant).query(UUID.class).single();
    }

    private JsonNode post(String path, Map<String, Object> body) {
        var response = rest.exchange("/api/v1" + path, HttpMethod.POST, new HttpEntity<>(body, headers()),
                JsonNode.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).as("%s -> %s", path, response.getBody()).isTrue();
        return response.getBody();
    }

    private HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth(ExternalWorkerFixture.OWNER, ExternalWorkerFixture.PASSWORD);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static UUID id(JsonNode body) {
        return UUID.fromString(body.path("id").asText());
    }

    private static void sleepBriefly() {
        try {
            Thread.sleep(30);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
