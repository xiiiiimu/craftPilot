package com.craftpilot;

import static com.craftpilot.ExternalWorkerFixture.call;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.craftpilot.ExternalWorkerFixture.Reply;
import com.craftpilot.common.ApiFailure;
import com.craftpilot.events.OutboxDispatcher;
import com.craftpilot.runtime.external.InternalServer;
import com.craftpilot.runtime.external.RunTokenClaims;
import com.craftpilot.runtime.external.RunTokenService;
import com.craftpilot.runtime.platform.AgentPlatformClient;
import com.craftpilot.runtime.release.AgentSpecResolver;
import com.craftpilot.runtime.worker.RunWorker;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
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
 * U4-3: workflow {@code agent-platform}. Allocation creates the run on the agent platform (client mocked) and keeps a
 * passive pointer here that the Java worker never claims; this class sets the U4-6 default
 * {@code agent-platform} so tickets without a workflow go to the platform; the business port accepts the
 * platform's run tokens on the pointer and refuses them once the ticket is cancelled.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class AgentPlatformWorkflowTest {
    static final String PLATFORM = "agent-platform";
    static final String SECRET = "worker-secret-" + UUID.randomUUID() + UUID.randomUUID();
    static final String TOKEN_KEY = "run-token-key-" + UUID.randomUUID() + UUID.randomUUID();
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-agent-platform";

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
        // U4-6 production default (overrides src/test/resources/application.properties).
        config.add("craftpilot.runtime.default-research-workflow", () -> PLATFORM);
    }

    @MockitoBean AgentPlatformClient platform;
    @Autowired OutboxDispatcher outbox;
    @Autowired AgentSpecResolver specs;
    @Autowired JdbcClient jdbc;
    @Autowired RunWorker worker;
    @Autowired InternalServer internalServer;
    @Autowired RunTokenService tokens;
    @Autowired TestRestTemplate rest;

    static ExternalWorkerFixture fixture;

    @BeforeAll
    static void fixtures(@Autowired JdbcClient jdbc, @Autowired PasswordEncoder encoder,
                         @Autowired MinioClient minio, @Autowired TestRestTemplate rest) throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        fixture = ExternalWorkerFixture.create(jdbc, encoder, rest);
    }

    @BeforeEach
    void freshPlatform() {
        jdbc.sql("""
                UPDATE agent_run SET status = 'CANCELLED', updated_at = clock_timestamp()
                WHERE merchant_id = :m AND status IN ('QUEUED','RUNNING','RECOVERING','CANCEL_REQUESTED')
                """).param("m", fixture.merchant).update();
        jdbc.sql("UPDATE outbox SET status = 'DELIVERED' WHERE merchant_id = :m AND status IN ('PENDING','FAILED')")
                .param("m", fixture.merchant).update();
        reset(platform);
        when(platform.create(any())).thenAnswer(call -> {
            AgentPlatformClient.CreateRequest request = call.getArgument(0);
            return new AgentPlatformClient.Created(request.ticketId(), request.runId(), "QUEUED", true);
        });
        when(platform.cancel(any(), any(), anyString(), anyString())).thenReturn("CANCEL_REQUESTED");
    }

    @Test
    void anAgentPlatformTicketCreatesThePlatformRunAndAPassivePointer() {
        JsonNode ticket = created(fixture.createTicket(PLATFORM));
        UUID ticketId = UUID.fromString(ticket.path("ticketId").asText());
        UUID run = UUID.fromString(ticket.path("runId").asText());

        ArgumentCaptor<AgentPlatformClient.CreateRequest> sent = ArgumentCaptor.forClass(
                AgentPlatformClient.CreateRequest.class);
        verify(platform).create(sent.capture());
        var request = sent.getValue();
        assertThat(request.merchantId()).isEqualTo(fixture.merchant);
        assertThat(request.surveyId()).isEqualTo(fixture.surveyId);
        assertThat(request.ticketId()).isEqualTo(ticketId);
        assertThat(request.runId()).isEqualTo(run);
        assertThat(request.objective()).isEqualTo("Decide whether to produce");
        assertThat(request.revisionIds()).containsExactly(fixture.revision);
        assertThat(request.createdBy()).isEqualTo(owner());
        assertThat(request.idempotencyKey()).isEqualTo("ticket:" + ticketId + ":attempt:1");

        var pointer = jdbc.sql("""
                SELECT r.workflow_id, r.status, r.lease_owner, r.lease_until IS NULL AS unleased, a.status AS attempt,
                       s.status AS assignment, s.capability_profile
                FROM agent_run r
                JOIN agent_run_attempt a ON a.merchant_id = r.merchant_id AND a.id = r.attempt_id
                JOIN assignment s ON s.merchant_id = a.merchant_id AND s.id = a.assignment_id
                WHERE r.merchant_id = :m AND r.id = :run
                """).param("m", fixture.merchant).param("run", run).query().singleRow();
        assertThat(pointer).containsEntry("workflow_id", PLATFORM).containsEntry("status", "RUNNING")
                .containsEntry("unleased", true).containsEntry("attempt", "EXECUTING")
                .containsEntry("assignment", "CLAIMED").containsEntry("capability_profile", PLATFORM);
        assertThat(pointer.get("lease_owner")).isNull();
        assertThat(ticket.path("status").asText()).isEqualTo("RUNNING");
    }

    @Test
    void theJavaWorkerNeverClaimsAnAgentPlatformRun() {
        UUID run = fixture.createRun(PLATFORM);
        assertThat(worker.claimAndRun(1)).isZero();
        jdbc.sql("UPDATE agent_run SET lease_until = clock_timestamp() - interval '1 minute' WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).update();
        assertThat(worker.claimAndRun(1)).isZero();
        assertThat(jdbc.sql("SELECT status || ':' || lease_epoch FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).query(String.class).single()).isEqualTo("RUNNING:0");
    }

    @Test
    void aTicketWithoutAWorkflowUsesTheAgentPlatformDefault() {
        UUID run = fixture.createRun(null);
        assertThat(jdbc.sql("SELECT workflow_id || ':' || status FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).query(String.class).single())
                .isEqualTo(PLATFORM + ":RUNNING");
        verify(platform).create(any());
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM agent_run WHERE merchant_id = :m AND id = :id AND workflow_id = 'launch-research-r3'
                """).param("m", fixture.merchant).param("id", run).query(Long.class).single()).isZero();
    }

    @Test
    void aPlatformThatCannotTakeTheRunLeavesNoTicketBehind() {
        reset(platform);
        when(platform.create(any())).thenThrow(
                ApiFailure.unavailable("AGENT_PLATFORM_UNAVAILABLE", "Agent platform is unavailable"));
        long before = runs();

        var response = fixture.createTicket(PLATFORM);

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody().path("code").asText()).isEqualTo("AGENT_PLATFORM_UNAVAILABLE");
        assertThat(runs()).isEqualTo(before);
    }

    @Test
    void defaultPlatformPathDoesNotFallBackToJavaWhenThePlatformIsUnreachable() {
        // Create is delivered synchronously to the platform; on failure the transaction rolls back — no Java
        // launch-research-r3 run is created, and the API surfaces AGENT_PLATFORM_UNAVAILABLE (queryable code/message).
        reset(platform);
        when(platform.create(any())).thenThrow(
                ApiFailure.unavailable("AGENT_PLATFORM_UNAVAILABLE", "Agent platform is unavailable"));
        long javaRunsBefore = jdbc.sql("""
                SELECT COUNT(*) FROM agent_run WHERE merchant_id = :m AND workflow_id = 'launch-research-r3'
                """).param("m", fixture.merchant).query(Long.class).single();
        long platformRunsBefore = jdbc.sql("""
                SELECT COUNT(*) FROM agent_run WHERE merchant_id = :m AND workflow_id = :wf
                """).param("m", fixture.merchant).param("wf", PLATFORM).query(Long.class).single();
        long ticketsBefore = jdbc.sql("SELECT COUNT(*) FROM ticket WHERE merchant_id = :m")
                .param("m", fixture.merchant).query(Long.class).single();

        var response = fixture.createTicket(null);

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody().path("code").asText()).isEqualTo("AGENT_PLATFORM_UNAVAILABLE");
        assertThat(response.getBody().path("message").asText()).containsIgnoringCase("unavailable");
        verify(platform, atLeastOnce()).create(any());
        assertThat(worker.claimAndRun(1)).isZero();
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM agent_run WHERE merchant_id = :m AND workflow_id = 'launch-research-r3'
                """).param("m", fixture.merchant).query(Long.class).single()).isEqualTo(javaRunsBefore);
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM agent_run WHERE merchant_id = :m AND workflow_id = :wf
                """).param("m", fixture.merchant).param("wf", PLATFORM).query(Long.class).single())
                .isEqualTo(platformRunsBefore);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM ticket WHERE merchant_id = :m")
                .param("m", fixture.merchant).query(Long.class).single()).isEqualTo(ticketsBefore);
    }

    @Test
    void theBusinessPortTakesPlatformTokensOnThePointerUntilTheTicketIsCancelled() {
        JsonNode ticket = created(fixture.createTicket(PLATFORM));
        UUID ticketId = UUID.fromString(ticket.path("ticketId").asText());
        UUID run = UUID.fromString(ticket.path("runId").asText());
        // a token the platform issued for its own lease: worker and epoch the business side never saw
        String token = tokens.issue(new RunTokenClaims(fixture.merchant, run, fixture.surveyId, ticketId,
                UUID.randomUUID(), 3, "ap-worker-1", Instant.now().plusSeconds(60).toEpochMilli(),
                List.of(fixture.revision)));

        Reply counts = call(internalServer.localPort(), "POST", "/internal/v1/business/survey:counts", SECRET, token,
                Map.of());
        assertThat(counts.status()).as("counts -> %s", counts.body()).isEqualTo(200);
        assertThat(counts.body().path("activeEvidence").asLong()).isZero();
        assertThat(counts.body().path("openIssues").asLong()).isZero();
        assertThat(call(internalServer.localPort(), "POST", "/internal/v1/business/memory:list", SECRET, token,
                Map.of()).status()).isEqualTo(200);

        clearInvocations(platform);
        var cancel = rest.exchange("/api/v1/merchants/" + fixture.merchant + "/tickets/" + ticketId + "/cancel",
                HttpMethod.POST, new HttpEntity<>(Map.of("expectedVersion", ticket.path("version").asLong(),
                        "reason", "merchant cancelled"), ExternalWorkerFixture.headers()), JsonNode.class);
        assertThat(cancel.getStatusCode().is2xxSuccessful()).as("cancel -> %s", cancel.getBody()).isTrue();
        outbox.dispatchOnce(); // the platform cancel is delivered through the outbox
        verify(platform).cancel(eq(fixture.merchant), eq(ticketId), eq("merchant cancelled"), anyString());
        assertThat(jdbc.sql("SELECT status FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", fixture.merchant).param("id", run).query(String.class).single()).isEqualTo("CANCELLED");

        Reply refused = call(internalServer.localPort(), "POST", "/internal/v1/business/survey:counts", SECRET, token,
                Map.of());
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.code()).isEqualTo("RUN_CANCELLED");
    }

    @Test
    void theResearchSpecIsServedOnTheManagementPortAsTheResolverResolvesIt() {
        var spec = specs.research();
        Reply reply = call(internalServer.localPort(), "GET", "/internal/v1/agent-specs/research", SECRET, null, null);
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body().path("specId").asText()).isEqualTo(spec.id());
        assertThat(reply.body().path("version").asText()).isEqualTo(spec.version());
        assertThat(reply.body().path("contentHash").asText()).isEqualTo(spec.contentHash());
        assertThat(reply.body().path("instructions").asText()).isEqualTo(spec.instructions());
        assertThat(call(internalServer.localPort(), "GET", "/internal/v1/agent-specs/research", "wrong", null, null)
                .status()).isEqualTo(401);
    }

    @Test
    void theToolReleaseIsServedForPlatformStartupHashCheck() {
        Reply reply = call(internalServer.localPort(), "GET", "/internal/v1/tool-release", SECRET, null, null);
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body().path("contentHash").asText()).startsWith("sha256:");
        assertThat(reply.body().path("tools").isArray()).isTrue();
        assertThat(reply.body().path("tools").size()).isGreaterThanOrEqualTo(6);
        assertThat(reply.body().path("tools").get(0).path("toolName").asText()).isNotBlank();
        assertThat(reply.body().path("tools").get(0).path("inputSchema").isObject()).isTrue();
        assertThat(call(internalServer.localPort(), "GET", "/internal/v1/tool-release", "wrong", null, null)
                .status()).isEqualTo(401);
    }

    @Test
    void aSucceededPlatformRunCompletesThePointerAndTicketIdempotently() {
        JsonNode ticket = created(fixture.createTicket(PLATFORM));
        UUID ticketId = UUID.fromString(ticket.path("ticketId").asText());
        UUID run = UUID.fromString(ticket.path("runId").asText());
        Map<String, Object> body = Map.of("merchantId", fixture.merchant, "status", "SUCCEEDED",
                "finalOutput", Map.of("recommendation", "PRODUCE", "summary", "Clear preference",
                        "evidenceIds", List.of()));

        Reply first = terminal(run, body);
        assertThat(first.status()).as("terminal -> %s", first.body()).isEqualTo(200);
        assertThat(first.body().path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(first.body().path("ticketStatus").asText()).isEqualTo("COMPLETED");
        assertThat(first.body().path("applied").asBoolean()).isTrue();
        var pointer = jdbc.sql("""
                SELECT r.status, r.final_output_json->>'recommendation' AS recommendation, a.status AS attempt,
                       s.status AS assignment, t.status AS ticket
                FROM agent_run r
                JOIN agent_run_attempt a ON a.merchant_id = r.merchant_id AND a.id = r.attempt_id
                JOIN assignment s ON s.merchant_id = a.merchant_id AND s.id = a.assignment_id
                JOIN ticket t ON t.merchant_id = r.merchant_id AND t.id = r.ticket_id
                WHERE r.merchant_id = :m AND r.id = :run
                """).param("m", fixture.merchant).param("run", run).query().singleRow();
        assertThat(pointer).containsEntry("status", "SUCCEEDED").containsEntry("recommendation", "PRODUCE")
                .containsEntry("attempt", "SUCCEEDED").containsEntry("assignment", "DONE")
                .containsEntry("ticket", "COMPLETED");
        long version = jdbc.sql("SELECT version FROM ticket WHERE merchant_id = :m AND id = :t")
                .param("m", fixture.merchant).param("t", ticketId).query(Long.class).single();

        Reply again = terminal(run, body);
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.body().path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(again.body().path("applied").asBoolean()).isFalse();
        assertThat(jdbc.sql("SELECT version FROM ticket WHERE merchant_id = :m AND id = :t")
                .param("m", fixture.merchant).param("t", ticketId).query(Long.class).single()).isEqualTo(version);
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM runtime_event WHERE merchant_id = :m AND run_id = :run AND event_type = 'RUN_SUCCEEDED'
                """).param("m", fixture.merchant).param("run", run).query(Long.class).single()).isEqualTo(1L);

        Reply conflict = terminal(run, Map.of("merchantId", fixture.merchant, "status", "FAILED"));
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.code()).isEqualTo("RUN_TERMINAL_CONFLICT");
        assertThat(terminal(run, Map.of("merchantId", UUID.randomUUID(), "status", "SUCCEEDED")).status())
                .isEqualTo(404);
        assertThat(terminal(run, Map.of("merchantId", fixture.merchant, "status", "RUNNING")).status())
                .isEqualTo(422);
    }

    @Test
    void aFailedPlatformRunFailsThePointerAndTicketWithItsReason() {
        JsonNode ticket = created(fixture.createTicket(PLATFORM));
        UUID run = UUID.fromString(ticket.path("runId").asText());
        Reply reply = terminal(run, Map.of("merchantId", fixture.merchant, "status", "FAILED",
                "terminalReason", "WRITEBACK_FAILED"));
        assertThat(reply.status()).as("terminal -> %s", reply.body()).isEqualTo(200);
        var pointer = jdbc.sql("""
                SELECT r.status, r.terminal_reason, a.status AS attempt, s.status AS assignment, t.status AS ticket,
                       t.terminal_reason AS ticket_reason
                FROM agent_run r
                JOIN agent_run_attempt a ON a.merchant_id = r.merchant_id AND a.id = r.attempt_id
                JOIN assignment s ON s.merchant_id = a.merchant_id AND s.id = a.assignment_id
                JOIN ticket t ON t.merchant_id = r.merchant_id AND t.id = r.ticket_id
                WHERE r.merchant_id = :m AND r.id = :run
                """).param("m", fixture.merchant).param("run", run).query().singleRow();
        assertThat(pointer).containsEntry("status", "FAILED").containsEntry("terminal_reason", "WRITEBACK_FAILED")
                .containsEntry("attempt", "FAILED").containsEntry("assignment", "FAILED")
                .containsEntry("ticket", "FAILED").containsEntry("ticket_reason", "WRITEBACK_FAILED");
    }

    @Test
    void aCancelThePlatformMissesIsRetriedThroughTheOutbox() {
        JsonNode ticket = created(fixture.createTicket(PLATFORM));
        UUID ticketId = UUID.fromString(ticket.path("ticketId").asText());
        UUID run = UUID.fromString(ticket.path("runId").asText());
        when(platform.cancel(any(), eq(ticketId), anyString(), anyString()))
                .thenThrow(ApiFailure.unavailable("AGENT_PLATFORM_UNAVAILABLE", "Agent platform is unavailable"))
                .thenReturn("CANCEL_REQUESTED");

        var cancel = rest.exchange("/api/v1/merchants/" + fixture.merchant + "/tickets/" + ticketId + "/cancel",
                HttpMethod.POST, new HttpEntity<>(Map.of("expectedVersion", ticket.path("version").asLong(),
                        "reason", "merchant cancelled"), ExternalWorkerFixture.headers()), JsonNode.class);
        assertThat(cancel.getStatusCode().is2xxSuccessful()).as("cancel -> %s", cancel.getBody()).isTrue();
        verify(platform, never()).cancel(any(), eq(ticketId), anyString(), anyString()); // nothing inside the request

        outbox.dispatchOnce();
        assertThat(cancelEvent(ticketId)).isEqualTo("FAILED");
        jdbc.sql("""
                UPDATE outbox SET available_at = clock_timestamp()
                WHERE merchant_id = :m AND aggregate_id = :t AND event_type = 'AGENT_PLATFORM_CANCEL'
                """).param("m", fixture.merchant).param("t", ticketId).update();
        outbox.dispatchOnce();
        assertThat(cancelEvent(ticketId)).isEqualTo("DELIVERED");
        verify(platform, times(2)).cancel(fixture.merchant, ticketId, "merchant cancelled", "ticket-cancel:" + ticketId);

        // the platform then reports the cancellation it finished: the pointer already holds it
        Reply reported = terminal(run, Map.of("merchantId", fixture.merchant, "status", "CANCELLED",
                "terminalReason", "merchant cancelled"));
        assertThat(reported.status()).isEqualTo(200);
        assertThat(reported.body().path("applied").asBoolean()).isFalse();
        assertThat(reported.body().path("ticketStatus").asText()).isEqualTo("CANCELLED");
    }

    @Test
    void theRunStreamOfAPlatformRunIsProxiedFromThePlatformAndResumesAfterLastEventId() {
        UUID run = fixture.createRun(PLATFORM);
        List<AgentPlatformClient.Event> all = List.of(
                new AgentPlatformClient.Event(1, "RUN_QUEUED", "{}"),
                new AgentPlatformClient.Event(2, "TURN_STARTED", "{\"turnNo\":1}"),
                new AgentPlatformClient.Event(3, "TOOL_CALL", "{\"tool\":\"survey_get_stats\",\"ordinal\":0}"),
                new AgentPlatformClient.Event(4, "FINAL_ANSWER", "{\"recommendation\":\"PRODUCE\"}"));
        when(platform.events(eq(fixture.merchant), eq(run), anyLong())).thenAnswer(call -> {
            long after = call.getArgument(2);
            return new AgentPlatformClient.Events(all.stream().filter(e -> e.seq() > after).toList(), "SUCCEEDED");
        });
        String url = "/api/v1/merchants/" + fixture.merchant + "/runtime/runs/" + run + "/stream";

        var full = rest.exchange(url, HttpMethod.GET, new HttpEntity<>(ExternalWorkerFixture.headers()), String.class);
        assertThat(full.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(full.getBody()).contains("id:2").contains("event:TURN_STARTED").contains("id:3")
                .contains("event:FINAL_ANSWER").doesNotContain("RUN_QUEUED");

        var headers = ExternalWorkerFixture.headers();
        headers.set("Last-Event-ID", "2");
        var resumed = rest.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(resumed.getBody()).doesNotContain("id:2").contains("id:3").contains("event:TOOL_CALL")
                .contains("{\"tool\":\"survey_get_stats\",\"ordinal\":0}").contains("id:4");
        verify(platform).events(fixture.merchant, run, 2L);

        assertThat(rest.getForEntity(url, String.class).getStatusCode().value()).isEqualTo(401);
    }

    private Reply terminal(UUID run, Map<String, Object> body) {
        return call(internalServer.localPort(), "POST", "/internal/v1/runs/" + run + ":terminal", SECRET, null, body);
    }

    private String cancelEvent(UUID ticketId) {
        return jdbc.sql("""
                SELECT status FROM outbox
                WHERE merchant_id = :m AND aggregate_id = :t AND event_type = 'AGENT_PLATFORM_CANCEL'
                """).param("m", fixture.merchant).param("t", ticketId).query(String.class).single();
    }

    private static JsonNode created(org.springframework.http.ResponseEntity<JsonNode> response) {
        assertThat(response.getStatusCode().is2xxSuccessful()).as("create -> %s", response.getBody()).isTrue();
        return response.getBody();
    }

    private UUID owner() {
        return jdbc.sql("SELECT id FROM principal WHERE login = :login").param("login", ExternalWorkerFixture.OWNER)
                .query(UUID.class).single();
    }

    private long runs() {
        return jdbc.sql("SELECT COUNT(*) FROM agent_run WHERE merchant_id = :m").param("m", fixture.merchant)
                .query(Long.class).single();
    }
}
