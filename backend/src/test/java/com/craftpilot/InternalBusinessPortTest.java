package com.craftpilot;

import static com.craftpilot.ExternalWorkerFixture.call;
import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.ExternalWorkerFixture.Reply;
import com.craftpilot.runtime.external.InternalServer;
import com.craftpilot.runtime.external.RunTokenClaims;
import com.craftpilot.runtime.external.RunTokenService;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.util.LinkedHashMap;
import java.util.List;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * U3-3 (agent-platform contract 8): {@code BusinessPort} over HTTP on the management port. Each method is checked for
 * its authorization scope (the run token, never the request body), idempotency and cross-tenant rejection.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class InternalBusinessPortTest {
    static final String LG = "launch-research-lg";
    static final String BASE = "/internal/v1/business";
    static final String SECRET = "worker-secret-" + UUID.randomUUID() + UUID.randomUUID();
    static final String TOKEN_KEY = "run-token-key-" + UUID.randomUUID() + UUID.randomUUID();
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-internal-business";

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
        config.add("CRAFTPILOT_JDBC_URL", InternalBusinessPortTest::jdbcUrl);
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
    @Autowired InternalServer internalServer;
    @Autowired RunTokenService tokens;

    static ExternalWorkerFixture fixture;

    @BeforeAll
    static void fixtures(@Autowired JdbcClient jdbc, @Autowired PasswordEncoder encoder,
                         @Autowired MinioClient minio, @Autowired TestRestTemplate rest) throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        fixture = ExternalWorkerFixture.create(jdbc, encoder, rest);
    }

    /** Claims are global: end whatever an earlier test left claimable so each test claims its own run. */
    @BeforeEach
    void endLeftoverRuns() {
        jdbc.sql("""
                UPDATE agent_run SET status = 'CANCELLED', updated_at = clock_timestamp()
                WHERE merchant_id = :m AND status IN ('QUEUED','RUNNING','RECOVERING','CANCEL_REQUESTED')
                """).param("m", fixture.merchant).update();
    }

    // ------------------------------------------------------------------ authorization scope

    @Test
    void runTokenCarriesTheTicketRevisions() {
        String token = claimToken();
        RunTokenClaims claims = tokens.verify(token);
        assertThat(claims.revisionIds()).containsExactly(fixture.revision);
    }

    @Test
    void sampleSnapshotAndEvidenceVerifyAnswerWithinTheTokenScope() {
        String token = claimToken();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("revisionId", fixture.revision);
        body.put("merchantId", UUID.randomUUID()); // ignored: the scope comes from the token

        Reply snapshot = post("/sample:snapshot", token, body);
        assertThat(snapshot.status()).as("snapshot -> %s", snapshot.body()).isEqualTo(200);
        assertThat(snapshot.body().path("revisionId").asText()).isEqualTo(fixture.revision.toString());
        assertThat(snapshot.body().path("surveyId").asText()).isEqualTo(fixture.surveyId.toString());
        assertThat(snapshot.body().path("bom").get(0).path("materialCode").asText()).isEqualTo("LIN-1");

        Reply stats = post("/survey:stats", token, Map.of("revisionId", fixture.revision));
        assertThat(stats.status()).isEqualTo(200);
        assertThat(stats.body().has("polls")).isTrue();

        UUID unknown = UUID.randomUUID();
        Reply verified = post("/evidence:verify", token, Map.of("evidenceIds", List.of(unknown)));
        assertThat(verified.status()).as("verify -> %s", verified.body()).isEqualTo(200);
        assertThat(verified.body().path("validIds").isEmpty()).isTrue();
        assertThat(verified.body().path("invalidIds").get(0).asText()).isEqualTo(unknown.toString());
        assertThat(verified.body().path("valid").path(unknown.toString()).asBoolean(true)).isFalse();

        Reply window = call(internalServer.localPort(), "GET", BASE + "/surveys/" + fixture.surveyId + "/window",
                SECRET, token, null);
        assertThat(window.status()).isEqualTo(200);
        assertThat(window.body().path("status").asText()).isEqualTo("ACTIVE");
    }

    @Test
    void revisionOrSurveyOutsideTheTokenIsForbidden() {
        String token = claimToken();
        UUID foreignRevision = UUID.randomUUID();

        Reply snapshot = post("/sample:snapshot", token, Map.of("revisionId", foreignRevision));
        assertThat(snapshot.status()).isEqualTo(403);
        assertThat(snapshot.code()).isEqualTo("FORBIDDEN");
        assertThat(post("/survey:stats", token, Map.of("revisionId", foreignRevision)).code())
                .isEqualTo("FORBIDDEN");
        assertThat(post("/evidence:search", token, Map.of("revisionId", foreignRevision, "query", "linen")).code())
                .isEqualTo("FORBIDDEN");
        assertThat(call(internalServer.localPort(), "GET", BASE + "/surveys/" + UUID.randomUUID() + "/window",
                SECRET, token, null).code()).isEqualTo("FORBIDDEN");
    }

    @Test
    void tokenOfAnotherMerchantOrNoTokenIsRejected() {
        String token = claimToken();
        RunTokenClaims claims = tokens.verify(token);
        String crossTenant = tokens.issue(new RunTokenClaims(UUID.randomUUID(), claims.runId(), claims.surveyId(),
                claims.ticketId(), claims.taskId(), claims.leaseEpoch(), claims.workerId(), claims.exp(),
                claims.revisionIds()));

        Reply foreign = post("/sample:snapshot", crossTenant, Map.of("revisionId", fixture.revision));
        assertThat(foreign.status()).isEqualTo(409);
        assertThat(foreign.code()).isEqualTo("RUN_NOT_ACTIVE");

        Reply missing = post("/sample:snapshot", null, Map.of("revisionId", fixture.revision));
        assertThat(missing.status()).isEqualTo(401);
        assertThat(missing.code()).isEqualTo("RUN_TOKEN_INVALID");

        Reply noCredential = call(internalServer.localPort(), "POST", BASE + "/sample:snapshot", null, token,
                Map.of("revisionId", fixture.revision));
        assertThat(noCredential.status()).isEqualTo(401);
        assertThat(noCredential.code()).isEqualTo("UNAUTHENTICATED");
    }

    @Test
    void cancelledRunTokenCannotWriteBack() {
        String token = claimToken();
        UUID run = tokens.verify(token).runId();
        fixture.cancelRun(run);

        Reply reply = post("/reports", token, Map.of("content", Map.of("recommendation", "HOLD"),
                "evidenceIds", List.of()));
        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.code()).isEqualTo("RUN_CANCELLED");
        assertThat(reportCount(run)).isZero();
    }

    @Test
    void remainingReadsAndMemoryProposalStayInTheTokenScope() {
        String token = claimToken();

        Reply memory = post("/memory:list", token, Map.of("merchantId", UUID.randomUUID()));
        assertThat(memory.status()).as("memory -> %s", memory.body()).isEqualTo(200);
        assertThat(memory.body().path("items").isArray()).isTrue();

        Reply since = post("/evidence:since", token, Map.of("since", "2026-01-01T00:00:00Z",
                "surveyId", UUID.randomUUID()));
        assertThat(since.status()).as("since -> %s", since.body()).isEqualTo(200);
        assertThat(since.body().path("evidenceIds").isArray()).isTrue();

        Reply comparison = post("/vision:comparison", token, Map.of("comparisonId", UUID.randomUUID()));
        assertThat(comparison.code()).isEqualTo("NOT_FOUND");

        Reply blankQuery = post("/evidence:search", token, Map.of("revisionId", fixture.revision, "query", " "));
        assertThat(blankQuery.code()).isEqualTo("INVALID_REQUEST");

        Reply noEvidence = post("/memory/proposals", token, Map.of("summary", "likes linen", "scopeType", "SURVEY",
                "scopeKey", fixture.surveyId.toString(), "evidenceIds", List.of()));
        assertThat(noEvidence.code()).isEqualTo("INVALID_REQUEST");
        Reply foreignEvidence = post("/memory/proposals", token, Map.of("summary", "likes linen",
                "scopeType", "SURVEY", "scopeKey", fixture.surveyId.toString(),
                "evidenceIds", List.of(UUID.randomUUID()), "idempotencyKey", "k-" + UUID.randomUUID()));
        assertThat(foreignEvidence.code()).isEqualTo("EVIDENCE_INVALID");
    }

    // ------------------------------------------------------------------ idempotent write-backs

    @Test
    void publishResearchReportAndDecisionAreIdempotent() {
        String token = claimToken();
        UUID run = tokens.verify(token).runId();
        Map<String, Object> report = Map.of(
                "content", Map.of("recommendation", "HOLD", "summary", "thin evidence"),
                "evidenceIds", List.of());

        Reply first = post("/reports", token, report);
        Reply retry = post("/reports", token, report);
        assertThat(first.status()).as("report -> %s", first.body()).isEqualTo(200);
        assertThat(first.body().path("created").asBoolean()).isTrue();
        assertThat(retry.status()).isEqualTo(200);
        assertThat(retry.body().path("created").asBoolean()).isFalse();
        assertThat(retry.body().path("reportId").asText()).isEqualTo(first.body().path("reportId").asText());
        assertThat(reportCount(run)).isEqualTo(1);

        Map<String, Object> decision = Map.of("reportId", first.body().path("reportId").asText(),
                "revisionId", fixture.revision, "recommendation", "HOLD");
        Reply requested = post("/decisions", token, decision);
        Reply again = post("/decisions", token, decision);
        assertThat(requested.status()).as("decision -> %s", requested.body()).isEqualTo(200);
        assertThat(requested.body().path("created").asBoolean()).isTrue();
        assertThat(requested.body().path("status").asText()).isEqualTo("PENDING");
        assertThat(again.body().path("created").asBoolean()).isFalse();
        assertThat(again.body().path("decisionId").asText()).isEqualTo(requested.body().path("decisionId").asText());

        Reply foreignRevision = post("/decisions", token, Map.of("reportId", first.body().path("reportId").asText(),
                "revisionId", UUID.randomUUID(), "recommendation", "HOLD"));
        assertThat(foreignRevision.code()).isEqualTo("FORBIDDEN");
    }

    @Test
    void reportCitingEvidenceOutsideTheTicketIsRejected() {
        String token = claimToken();
        UUID run = tokens.verify(token).runId();

        Reply reply = post("/reports", token, Map.of("content", Map.of("recommendation", "HOLD"),
                "evidenceIds", List.of(UUID.randomUUID())));

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.code()).isEqualTo("EVIDENCE_INVALID");
        assertThat(reportCount(run)).isZero();
    }

    // ------------------------------------------------------------------ follow-up

    @Test
    void submittedAndApprovedFollowupIsPublishedWithTheServiceCredentialOnly() {
        openIntakeForTwoHours();
        String token = claimToken();
        RunTokenClaims claims = tokens.verify(token);
        String key = "followup:" + claims.runId() + ":" + UUID.randomUUID() + ":1";
        Map<String, Object> followup = Map.of("question", "Which strap do you prefer?",
                "options", List.of("Leather", "Canvas"), "operationKey", key);

        Reply submitted = post("/followups", token, followup);
        assertThat(submitted.status()).as("submit -> %s", submitted.body()).isEqualTo(200);
        assertThat(submitted.body().path("status").asText()).isEqualTo("PENDING_APPROVAL");
        assertThat(submitted.body().path("created").asBoolean()).isTrue();
        UUID followupId = UUID.fromString(submitted.body().path("followupId").asText());
        Reply replay = post("/followups", token, followup);
        assertThat(replay.body().path("followupId").asText()).isEqualTo(followupId.toString());
        assertThat(replay.body().path("created").asBoolean()).isFalse();

        String path = BASE + "/followups/" + followupId + ":publish";
        Reply notApproved = call(internalServer.localPort(), "POST", path, SECRET, null,
                Map.of("merchantId", fixture.merchant));
        assertThat(notApproved.code()).isEqualTo("FOLLOWUP_NOT_AVAILABLE");

        approve(claims, followupId);
        assertThat(call(internalServer.localPort(), "POST", path, null, null, Map.of("merchantId", fixture.merchant))
                .status()).as("the service credential is still required").isEqualTo(401);
        assertThat(call(internalServer.localPort(), "POST", path, SECRET, null,
                Map.of("merchantId", UUID.randomUUID())).code()).as("another merchant").isEqualTo("NOT_FOUND");

        Reply published = call(internalServer.localPort(), "POST", path, SECRET, null,
                Map.of("merchantId", fixture.merchant));
        assertThat(published.status()).as("publish -> %s", published.body()).isEqualTo(200);
        String pollId = published.body().path("pollId").asText();
        assertThat(pollId).isNotBlank();
        Reply republished = call(internalServer.localPort(), "POST", path, SECRET, null,
                Map.of("merchantId", fixture.merchant));
        assertThat(republished.body().path("pollId").asText()).isEqualTo(pollId);
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM survey_poll WHERE merchant_id = :m AND survey_id = :s AND kind = 'FOLLOWUP'
                  AND id = :p
                """).param("m", fixture.merchant).param("s", fixture.surveyId).param("p", UUID.fromString(pollId))
                .query(Long.class).single()).isEqualTo(1);

        Reply count = call(internalServer.localPort(), "GET", BASE + "/followups/" + followupId + "/feedback-count",
                SECRET, token, null);
        assertThat(count.status()).isEqualTo(200);
        assertThat(count.body().path("total").asLong()).isZero();
    }

    @Test
    void followupOperationKeyMustBelongToTheTokenRun() {
        openIntakeForTwoHours();
        String token = claimToken();

        Reply reply = post("/followups", token, Map.of("question", "Any thoughts?",
                "operationKey", "followup:" + UUID.randomUUID() + ":t:1"));

        assertThat(reply.status()).isEqualTo(422);
        assertThat(reply.code()).isEqualTo("INVALID_REQUEST");
    }

    // ------------------------------------------------------------------ helpers

    private String claimToken() {
        fixture.createRun(LG);
        Reply claimed = call(internalServer.localPort(), "POST", "/internal/v1/runs:claim", SECRET, null,
                Map.of("workerId", "lg-business"));
        assertThat(claimed.status()).as("claim -> %s", claimed.body()).isEqualTo(200);
        return claimed.body().path("runToken").asText();
    }

    private Reply post(String path, String token, Object body) {
        return call(internalServer.localPort(), "POST", BASE + path, SECRET, token, body);
    }

    private void openIntakeForTwoHours() {
        jdbc.sql("""
                UPDATE survey_session SET status = 'ACTIVE', starts_at = clock_timestamp() - interval '1 minute',
                       intake_until = clock_timestamp() + interval '2 hours'
                WHERE merchant_id = :m AND id = :id
                """).param("m", fixture.merchant).param("id", fixture.surveyId).update();
    }

    /** What ApprovalService.decide leaves behind for an approved follow-up. */
    private void approve(RunTokenClaims claims, UUID followupId) {
        UUID owner = jdbc.sql("SELECT id FROM principal WHERE login = :login")
                .param("login", ExternalWorkerFixture.OWNER).query(UUID.class).single();
        UUID approvalId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO approval (merchant_id, id, survey_id, run_id, status, kind, decision_actor, decided_at)
                VALUES (:m, :id, :s, :r, 'APPROVED', 'FOLLOWUP', :actor, clock_timestamp())
                """).param("m", claims.merchantId()).param("id", approvalId).param("s", claims.surveyId())
                .param("r", claims.runId()).param("actor", owner).update();
        jdbc.sql("UPDATE followup_request SET approval_id = :a WHERE merchant_id = :m AND id = :id")
                .param("a", approvalId).param("m", claims.merchantId()).param("id", followupId).update();
    }

    private long reportCount(UUID run) {
        return jdbc.sql("SELECT COUNT(*) FROM research_report WHERE merchant_id = :m AND run_id = :r")
                .param("m", fixture.merchant).param("r", run).query(Long.class).single();
    }

    private static String jdbcUrl() {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=craftpilot_app,public";
    }
}
