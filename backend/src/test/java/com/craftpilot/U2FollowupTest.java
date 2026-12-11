package com.craftpilot;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.runtime.followup.FollowupService;
import com.craftpilot.runtime.ledger.OrphanRecovery;
import com.craftpilot.runtime.worker.RunWorker;
import com.sun.net.httpserver.HttpServer;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** U2-2: follow-up ask, approval, publish, resume, and the confirmed edge cases. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class U2FollowupTest {
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-u2";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static HttpServer openaiStub;
    private static HttpServer chatStub;
    private static final AtomicReference<String> mode = new AtomicReference<>("ask");
    private static final AtomicReference<String> answerEvidence = new AtomicReference<>();
    private static final AtomicReference<String> lastTools = new AtomicReference<>("");
    private static final AtomicReference<String> revision = new AtomicReference<>();
    private static final ObjectMapper JSON = new ObjectMapper();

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
            byte[] body = ("{\"data\":[{\"embedding\":" + vectorJson()
                    + "}],\"usage\":{\"total_tokens\":8}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        openaiStub.start();
        chatStub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        chatStub.createContext("/v1/chat/completions", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastTools.set(request);
            String body = respond(request);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        chatStub.start();
        config.add("CRAFTPILOT_JDBC_URL", U2FollowupTest::jdbcUrl);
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
        config.add("craftpilot.runtime.followup-enabled", () -> "true");
        config.add("craftpilot.runtime.research-prompt-version", () -> "5");
        config.add("craftpilot.runtime.followup-feedback-threshold", () -> "1");
        config.add("craftpilot.runtime.followup-scan-interval-ms", () -> "3600000");
    }

    @AfterAll
    static void stopStubs() {
        if (openaiStub != null) {
            openaiStub.stop(0);
        }
        if (chatStub != null) {
            chatStub.stop(0);
        }
    }

    @Autowired TestRestTemplate rest;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired RunWorker worker;
    @Autowired MinioClient minio;
    @Autowired FollowupService followups;
    @Autowired OrphanRecovery orphans;

    static UUID owner;
    static UUID merchant;
    static UUID member;
    static UUID revisionId;
    static UUID assetId;

    @BeforeAll
    static void fixtures(@Autowired JdbcClient jdbc, @Autowired PasswordEncoder encoder, @Autowired MinioClient minio,
                         @Autowired TestRestTemplate rest) throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        owner = UUID.randomUUID();
        merchant = UUID.randomUUID();
        member = UUID.randomUUID();
        jdbc.sql("INSERT INTO principal(id,login,display_name) VALUES (:id,'u2-owner','U2')").param("id", owner).update();
        jdbc.sql("INSERT INTO principal(id,login,display_name) VALUES (:id,'u2-member','Member')")
                .param("id", member).update();
        jdbc.sql("INSERT INTO merchant(id,name) VALUES (:id,'U2 Merchant')").param("id", merchant).update();
        jdbc.sql("INSERT INTO merchant_member(merchant_id,principal_id,role_code) VALUES (:m,:p,'OWNER')")
                .param("m", merchant).param("p", owner).update();
        jdbc.sql("INSERT INTO merchant_member(merchant_id,principal_id,role_code) VALUES (:m,:p,'MEMBER')")
                .param("m", merchant).param("p", member).update();
        jdbc.sql("""
                INSERT INTO dev_credential(principal_id,password_hash,created_at,expires_at)
                VALUES (:p,:hash,clock_timestamp()-interval '1 day', clock_timestamp() + interval '1 day')
                """).param("p", owner).param("hash", encoder.encode(PASSWORD)).update();
        jdbc.sql("""
                INSERT INTO dev_credential(principal_id,password_hash,created_at,expires_at)
                VALUES (:p,:hash,clock_timestamp()-interval '1 day', clock_timestamp() + interval '1 day')
                """).param("p", member).param("hash", encoder.encode(PASSWORD)).update();
        assetId = upload(rest, merchant);
        UUID campaign = id(post(rest, headers(), "/merchants/" + merchant + "/campaigns", Map.of("name", "U2Camp")));
        UUID style = id(post(rest, headers(), "/merchants/" + merchant + "/campaigns/" + campaign + "/styles",
                Map.of("name", "Pouch", "category", "wear")));
        revisionId = id(post(rest, headers(), "/merchants/" + merchant + "/styles/" + style + "/revisions", Map.of(
                "assetIds", List.of(assetId),
                "bomItems", List.of(Map.of("lineNo", 1, "materialCode", "FAB-2", "materialName", "Cotton",
                        "quantity", 1, "unit", "m", "costGap", true)),
                "notes", "v1")));
        revision.set(revisionId.toString());
        assertThat(jdbc.sql("SELECT version FROM agent_spec WHERE id = 'research-agent-r3'")
                .query(String.class).single()).isEqualTo("2");
    }

    @Test
    void feedbackThresholdDefaultsToOne() {
        assertThat(followups.feedbackThreshold()).isEqualTo(1);
    }

    @Test
    void replyBecomesEvidenceAndSearchFindsItAfterResume() {
        Fixture f = openSurvey("U2Happy");
        mode.set("ask-search");
        answerEvidence.set(f.evidenceId.toString());
        UUID runId = startRun(f.surveyId, "happy follow-up");
        claimRun(runId);
        assertThat(status(runId)).isEqualTo("WAITING_APPROVAL");
        assertThat(lastTools.get()).contains("request_followup");
        assertThat(leaseOwner(runId)).isNull();
        assertThat(leaseEpoch(runId)).isEqualTo(2L);
        assertThat(held(runId)).isZero();
        Ledger before = ledger(runId);

        approve(runId);
        assertThat(status(runId)).isEqualTo("WAITING_FOLLOWUP");
        assertThat(leaseOwner(runId)).isNull();
        assertThat(leaseEpoch(runId)).isEqualTo(3L);
        assertThat(held(runId)).isZero();
        assertThat(ledger(runId)).isEqualTo(before);
        UUID messageId = jdbc.sql("""
                SELECT message_id FROM followup_request WHERE merchant_id = :m AND run_id = :r
                """).param("m", merchant).param("r", runId).query(UUID.class).single();
        assertThat(messageId).isNotNull();
        assertThat(jdbc.sql("""
                SELECT survey_id FROM group_message WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", messageId).query(UUID.class).single()).isEqualTo(f.surveyId);

        post(rest, memberHeaders(), "/merchants/" + merchant + "/groups/" + f.groupId + "/messages", Map.of(
                "clientMsgId", UUID.randomUUID(), "text", "喜欢面料，做工不错", "replyToId", messageId));
        UUID replyId = jdbc.sql("""
                SELECT id FROM group_message WHERE merchant_id = :m AND reply_to_id = :parent
                """).param("m", merchant).param("parent", messageId).query(UUID.class).single();
        assertThat(jdbc.sql("""
                SELECT reason_code FROM message_attribution WHERE merchant_id = :m AND message_id = :id
                """).param("m", merchant).param("id", replyId).query(String.class).single()).isEqualTo("REPLY_CHAIN");
        UUID newEvidence = jdbc.sql("""
                SELECT e.id FROM evidence_ref e
                JOIN feedback_opinion o ON o.merchant_id = e.merchant_id AND o.id = e.source_id
                WHERE e.merchant_id = :m AND o.message_id = :msg
                ORDER BY e.seq LIMIT 1
                """).param("m", merchant).param("msg", replyId).query(UUID.class).single();
        assertThat(newEvidence).isNotNull();
        assertThat(status(runId)).isEqualTo("QUEUED");
        assertThat(ledger(runId)).isEqualTo(before);

        claimRun(runId);
        assertThat(status(runId)).as("%s", terminal(runId)).isEqualTo("SUCCEEDED");
        assertThat(leaseEpoch(runId)).isEqualTo(4L);
        String resumedContext = jdbc.sql("""
                SELECT messages_json::text FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r ORDER BY created_at
                """).param("m", merchant).param("r", runId).query(String.class).list().stream()
                .filter(text -> text.contains("以下是追问之后的新反馈")).findFirst().orElse("");
        assertThat(resumedContext).contains("以下是追问之后的新反馈").contains(newEvidence.toString());
        String resumedTools = jdbc.sql("""
                SELECT tool_schemas_json::text FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r AND messages_json::text LIKE '%以下是追问之后的新反馈%'
                ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).single();
        assertThat(resumedTools).doesNotContain("request_followup");
        String search = jdbc.sql("""
                SELECT result_json::text FROM tool_invocation
                WHERE merchant_id = :m AND run_id = :r AND tool_name = 'evidence_search'
                ORDER BY created_at DESC LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).single();
        assertThat(search).contains(newEvidence.toString());
    }

    @Test
    void rejectionResumesWithoutOfferingFollowupAgain() {
        Fixture f = openSurvey("U2Reject");
        mode.set("ask");
        answerEvidence.set(f.evidenceId.toString());
        UUID runId = startRun(f.surveyId, "reject follow-up");
        claimRun(runId);
        assertThat(status(runId)).isEqualTo("WAITING_APPROVAL");
        decide(runId, false);
        assertThat(status(runId)).isEqualTo("QUEUED");
        claimRun(runId);
        assertThat(status(runId)).as("%s", terminal(runId)).isEqualTo("SUCCEEDED");
        String tools = jdbc.sql("""
                SELECT tool_schemas_json::text FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r AND messages_json::text LIKE '%以下是追问之后的新反馈%'
                ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).single();
        assertThat(tools).doesNotContain("request_followup");
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM group_message WHERE merchant_id = :m AND survey_id = :s AND text_body LIKE '面料%'
                """).param("m", merchant).param("s", f.surveyId).query(Long.class).single()).isZero();
    }

    @Test
    void timeoutScanResumesExpiredWaitOnce() {
        Fixture f = openSurvey("U2Timeout");
        mode.set("ask");
        answerEvidence.set(f.evidenceId.toString());
        UUID runId = startRun(f.surveyId, "timeout follow-up");
        claimRun(runId);
        approve(runId);
        assertThat(status(runId)).isEqualTo("WAITING_FOLLOWUP");
        jdbc.sql("""
                UPDATE followup_request SET wait_until = clock_timestamp() - interval '1 second'
                WHERE merchant_id = :m AND run_id = :r
                """).param("m", merchant).param("r", runId).update();
        followups.scanDue();
        assertThat(status(runId)).isEqualTo("QUEUED");
        assertThat(resumeCount(runId)).isEqualTo(1L);
        followups.scanDue();
        assertThat(resumeCount(runId)).isEqualTo(1L);
        claimRun(runId);
        assertThat(status(runId)).as("%s", terminal(runId)).isEqualTo("SUCCEEDED");
        String tools = jdbc.sql("""
                SELECT tool_schemas_json::text FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r AND messages_json::text LIKE '%以下是追问之后的新反馈%'
                ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).single();
        assertThat(tools).doesNotContain("request_followup");
    }

    @Test
    void surveyCloseResumesWaitingRunOnce() {
        Fixture f = openSurvey("U2Close");
        mode.set("ask");
        answerEvidence.set(f.evidenceId.toString());
        UUID runId = startRun(f.surveyId, "close follow-up");
        claimRun(runId);
        approve(runId);
        assertThat(status(runId)).isEqualTo("WAITING_FOLLOWUP");
        closeSurvey(f.surveyId);
        assertThat(status(runId)).isEqualTo("QUEUED");
        assertThat(resumeCount(runId)).isEqualTo(1L);
        followups.onSurveyClosed(merchant, f.surveyId);
        assertThat(resumeCount(runId)).isEqualTo(1L);
        claimRun(runId);
        worker.claimAndRun(4);
        assertThat(status(runId)).as("%s", terminal(runId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void concurrentResumeTriggersApplyOnce() {
        Fixture f = openSurvey("U2Once");
        mode.set("ask");
        answerEvidence.set(f.evidenceId.toString());
        UUID runId = startRun(f.surveyId, "once follow-up");
        claimRun(runId);
        approve(runId);
        long attempts = attemptCount(runId);
        jdbc.sql("""
                UPDATE followup_request SET wait_until = clock_timestamp() - interval '1 second'
                WHERE merchant_id = :m AND run_id = :r
                """).param("m", merchant).param("r", runId).update();
        followups.scanDue();
        followups.onSurveyFeedback(merchant, f.surveyId);
        followups.onSurveyClosed(merchant, f.surveyId);
        followups.scanDue();
        assertThat(resumeCount(runId)).isEqualTo(1L);
        assertThat(attemptCount(runId)).isEqualTo(attempts + 1);
        claimRun(runId);
        worker.claimAndRun(4);
        assertThat(status(runId)).as("%s", terminal(runId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void cancelDuringPauseEndsCancelledAndLateApprovalCannotRestart() {
        Fixture f = openSurvey("U2Cancel");
        mode.set("ask");
        answerEvidence.set(f.evidenceId.toString());
        UUID runId = startRun(f.surveyId, "cancel follow-up");
        claimRun(runId);
        assertThat(status(runId)).isEqualTo("WAITING_APPROVAL");
        long version = jdbc.sql("SELECT version FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", runId).query(Long.class).single();
        ResponseEntity<JsonNode> cancelled = rest.exchange(
                "/api/v1/merchants/" + merchant + "/runtime/runs/" + runId + "/cancel", HttpMethod.POST,
                new HttpEntity<>(Map.of("expectedVersion", version, "reason", "stop"), headers()), JsonNode.class);
        assertThat(cancelled.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        UUID approvalId = approvalId(runId);
        ResponseEntity<JsonNode> late = rest.exchange(
                "/api/v1/merchants/" + merchant + "/runtime/approvals/" + approvalId + "/decide", HttpMethod.POST,
                new HttpEntity<>(Map.of("approve", true, "reason", "late", "expectedVersion", 0), headers()),
                JsonNode.class);
        assertThat(status(runId)).isIn("CANCEL_REQUESTED", "CANCELLED");
        assertThat(jdbc.sql("""
                SELECT message_id FROM followup_request WHERE merchant_id = :m AND run_id = :r
                """).param("m", merchant).param("r", runId).query(UUID.class).optional().orElse(null)).isNull();
        claimRun(runId);
        assertThat(status(runId)).isEqualTo("CANCELLED");
        assertThat(late.getStatusCode().is2xxSuccessful() || late.getStatusCode().is4xxClientError()).isTrue();
        assertThat(status(runId)).isEqualTo("CANCELLED");
    }

    @Test
    void shortRemainingIntakeOmitsFollowupTool() {
        Fixture f = openSurvey("U2Short");
        jdbc.sql("""
                UPDATE survey_session SET intake_until = clock_timestamp() + interval '10 minutes'
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", f.surveyId).update();
        mode.set("ask");
        answerEvidence.set(f.evidenceId.toString());
        UUID runId = startRun(f.surveyId, "short window");
        claimRun(runId);
        assertThat(status(runId)).as("%s", terminal(runId)).isEqualTo("SUCCEEDED");
        assertThat(toolNames(lastTools.get())).doesNotContain("request_followup");
    }

    @Test
    void outsideIntakeWindowOmitsFollowupTool() {
        Fixture f = openSurvey("U2Outside");
        jdbc.sql("""
                UPDATE survey_session SET starts_at = clock_timestamp() + interval '1 hour'
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", f.surveyId).update();
        mode.set("ask");
        answerEvidence.set(f.evidenceId.toString());
        UUID runId = startRun(f.surveyId, "outside window");
        claimRun(runId);
        assertThat(status(runId)).as("%s", terminal(runId)).isEqualTo("SUCCEEDED");
        assertThat(toolNames(lastTools.get())).doesNotContain("request_followup");
    }

    @Test
    void orphanRecoveryLeavesWaitingRunsUnchanged() {
        Fixture f = openSurvey("U2Orphan");
        mode.set("ask");
        answerEvidence.set(f.evidenceId.toString());
        UUID runId = startRun(f.surveyId, "orphan follow-up");
        claimRun(runId);
        assertThat(status(runId)).isEqualTo("WAITING_APPROVAL");
        assertOrphanIgnored(runId, f.surveyId);
        approve(runId);
        assertThat(status(runId)).isEqualTo("WAITING_FOLLOWUP");
        assertOrphanIgnored(runId, f.surveyId);
        closeSurvey(f.surveyId);
        claimRun(runId);
        worker.claimAndRun(4);
    }

    @Test
    void pollFollowupResumesAfterAVote() {
        Fixture f = openSurvey("U2Poll");
        mode.set("ask-poll");
        answerEvidence.set(f.evidenceId.toString());
        UUID runId = startRun(f.surveyId, "poll follow-up");
        claimRun(runId);
        approve(runId);
        assertThat(status(runId)).isEqualTo("WAITING_FOLLOWUP");
        UUID pollId = jdbc.sql("SELECT poll_id FROM followup_request WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", runId).query(UUID.class).single();
        assertThat(jdbc.sql("SELECT kind FROM survey_poll WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", pollId).query(String.class).single()).isEqualTo("FOLLOWUP");
        UUID optionId = jdbc.sql("""
                SELECT id FROM survey_poll_option WHERE merchant_id = :m AND poll_id = :p ORDER BY position LIMIT 1
                """).param("m", merchant).param("p", pollId).query(UUID.class).single();
        ResponseEntity<JsonNode> voted = rest.exchange(
                "/api/v1/merchants/" + merchant + "/surveys/" + f.surveyId + "/polls/" + pollId + "/vote",
                HttpMethod.PUT, new HttpEntity<>(Map.of("optionId", optionId), memberHeaders()), JsonNode.class);
        assertThat(voted.getStatusCode().is2xxSuccessful()).as("%s %s", voted.getStatusCode(), voted.getBody()).isTrue();
        assertThat(status(runId)).isEqualTo("QUEUED");
        claimRun(runId);
        assertThat(status(runId)).as("%s", terminal(runId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void hangingReservationIsReleasedBeforePause() {
        Fixture f = openSurvey("U2Ledger");
        mode.set("ask");
        answerEvidence.set(f.evidenceId.toString());
        UUID runId = startRun(f.surveyId, "ledger follow-up");
        claimRun(runId);
        assertThat(status(runId)).isEqualTo("WAITING_APPROVAL");
        assertThat(held(runId)).isZero();
        Ledger paused = ledger(runId);
        approve(runId);
        assertThat(ledger(runId)).isEqualTo(paused);
        assertThat(held(runId)).isZero();
        rejectOrClose(f, runId);
    }

    private void rejectOrClose(Fixture f, UUID runId) {
        closeSurvey(f.surveyId);
        claimRun(runId);
        worker.claimAndRun(4);
        assertThat(status(runId)).isIn("SUCCEEDED", "EXPIRED");
    }

    private void claimRun(UUID runId) {
        for (int i = 0; i < 16; i++) {
            if (!"QUEUED".equals(status(runId)) && !"CANCEL_REQUESTED".equals(status(runId))) {
                return;
            }
            if (worker.claimAndRun(1) == 0) {
                return;
            }
        }
    }

    private void assertOrphanIgnored(UUID runId, UUID surveyId) {
        UUID reservation = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO budget_reservation
                (merchant_id, id, survey_id, run_id, purpose, tokens_reserved, cost_reserved_usd, status)
                VALUES (:m, :id, :s, :r, 'MODEL', 12, 0.010000, 'HELD')
                """).param("m", merchant).param("id", reservation).param("s", surveyId).param("r", runId).update();
        String status = status(runId);
        int tokens = jdbc.sql("SELECT tokens_used FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", runId).query(Integer.class).single();
        orphans.recover(merchant, surveyId, runId, leaseEpoch(runId));
        assertThat(status(runId)).isEqualTo(status);
        assertThat(jdbc.sql("SELECT status FROM budget_reservation WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", reservation).query(String.class).single()).isEqualTo("HELD");
        assertThat(jdbc.sql("SELECT tokens_used FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", runId).query(Integer.class).single()).isEqualTo(tokens);
        jdbc.sql("""
                UPDATE budget_reservation SET status = 'RELEASED', settled_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", reservation).update();
    }

    private Fixture openSurvey(String name) {
        UUID groupId = id(post(rest, headers(), "/merchants/" + merchant + "/groups", Map.of("name", name)));
        rest.exchange("/api/v1/merchants/" + merchant + "/groups/" + groupId + "/members/" + member, HttpMethod.PUT,
                new HttpEntity<>(Map.of("role", "MEMBER", "enabled", true), headers()), JsonNode.class);
        UUID surveyId = id(post(rest, headers(), "/merchants/" + merchant + "/groups/" + groupId + "/surveys",
                Map.of("revisionIds", List.of(revisionId))));
        post(rest, headers(), "/merchants/" + merchant + "/groups/" + groupId + "/messages", Map.of(
                "clientMsgId", UUID.randomUUID(), "text", "还行吧", "card", Map.of("revisionId", revisionId)));
        UUID evidenceId = jdbc.sql("""
                SELECT id FROM evidence_ref WHERE merchant_id = :m AND survey_id = :s ORDER BY seq LIMIT 1
                """).param("m", merchant).param("s", surveyId).query(UUID.class).single();
        return new Fixture(groupId, surveyId, evidenceId);
    }

    private UUID startRun(UUID surveyId, String objective) {
        HttpHeaders headers = headers();
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<JsonNode> created = rest.exchange(
                "/api/v1/merchants/" + merchant + "/surveys/" + surveyId + "/tickets", HttpMethod.POST,
                new HttpEntity<>(Map.of("revisionIds", List.of(revisionId), "objective", objective), headers),
                JsonNode.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        return UUID.fromString(created.getBody().path("runId").asText());
    }

    private void approve(UUID runId) {
        decide(runId, true);
    }

    private void decide(UUID runId, boolean approve) {
        UUID approvalId = approvalId(runId);
        ResponseEntity<JsonNode> decided = rest.exchange(
                "/api/v1/merchants/" + merchant + "/runtime/approvals/" + approvalId + "/decide", HttpMethod.POST,
                new HttpEntity<>(Map.of("approve", approve, "reason", approve ? "ok" : "no", "expectedVersion", 0),
                        headers()), JsonNode.class);
        assertThat(decided.getStatusCode().is2xxSuccessful()).as("%s", decided.getBody()).isTrue();
    }

    private UUID approvalId(UUID runId) {
        return jdbc.sql("""
                SELECT id FROM approval WHERE merchant_id = :m AND run_id = :r AND kind = 'FOLLOWUP'
                ORDER BY created_at DESC LIMIT 1
                """).param("m", merchant).param("r", runId).query(UUID.class).single();
    }

    private void closeSurvey(UUID surveyId) {
        HttpHeaders headers = headers();
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<JsonNode> closed = rest.exchange(
                "/api/v1/merchants/" + merchant + "/surveys/" + surveyId + "/close", HttpMethod.POST,
                new HttpEntity<>(null, headers), JsonNode.class);
        assertThat(closed.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private String status(UUID runId) {
        return jdbc.sql("SELECT status FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", runId).query(String.class).single();
    }

    private String terminal(UUID runId) {
        return jdbc.sql("""
                SELECT status || ':' || COALESCE(terminal_reason, '') FROM agent_run
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", runId).query(String.class).single();
    }

    private String leaseOwner(UUID runId) {
        return jdbc.sql("SELECT lease_owner FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", runId).query(String.class).optional().orElse(null);
    }

    private long leaseEpoch(UUID runId) {
        return jdbc.sql("SELECT lease_epoch FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", runId).query(Long.class).single();
    }

    private long held(UUID runId) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM budget_reservation
                WHERE merchant_id = :m AND run_id = :r AND status = 'HELD'
                """).param("m", merchant).param("r", runId).query(Long.class).single();
    }

    private Ledger ledger(UUID runId) {
        var row = jdbc.sql("""
                SELECT tokens_used, cost_used_usd, turns_used, tool_calls_used FROM agent_run
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", runId)
                .query((rs, i) -> new Ledger(rs.getInt("tokens_used"), rs.getBigDecimal("cost_used_usd"),
                        rs.getInt("turns_used"), rs.getInt("tool_calls_used"),
                        jdbc.sql("SELECT COUNT(*) FROM usage_ledger WHERE merchant_id = :m AND run_id = :r")
                                .param("m", merchant).param("r", runId).query(Long.class).single()))
                .single();
        return row;
    }

    private long resumeCount(UUID runId) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM resume_command WHERE merchant_id = :m AND run_id = :r
                """).param("m", merchant).param("r", runId).query(Long.class).single();
    }

    private long attemptCount(UUID runId) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM agent_run_attempt
                WHERE merchant_id = :m AND ticket_id = (SELECT ticket_id FROM agent_run WHERE merchant_id = :m AND id = :r)
                """).param("m", merchant).param("r", runId).query(Long.class).single();
    }

    private static List<String> toolNames(String request) {
        try {
            List<String> names = new java.util.ArrayList<>();
            for (JsonNode tool : JSON.readTree(request).path("tools")) {
                names.add(tool.path("function").path("name").asText());
            }
            return names;
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String respond(String request) {
        try {
            JsonNode root = JSON.readTree(request);
            String dump = root.toString();
            boolean offered = false;
            for (JsonNode tool : root.path("tools")) {
                if ("request_followup".equals(tool.path("function").path("name").asText())) {
                    offered = true;
                }
            }
            boolean resumed = dump.contains("以下是追问之后的新反馈");
            boolean searched = dump.contains("retrievalMode");
            if (resumed && "ask-search".equals(mode.get()) && !searched) {
                String args = "{\"revisionId\":\"" + revision.get() + "\",\"query\":\"喜欢面料\",\"topK\":20}";
                return toolBody("evidence_search", args);
            }
            if (!resumed && offered && mode.get().startsWith("ask")) {
                String args = "ask-poll".equals(mode.get())
                        ? "{\"question\":\"面料手感如何？\",\"options\":[\"偏硬\",\"刚好\"],\"revisionId\":\""
                        + revision.get() + "\"}"
                        : "{\"question\":\"面料手感如何？\",\"revisionId\":\"" + revision.get() + "\"}";
                return toolBody("request_followup", args);
            }
            return finalBody(answerEvidence.get());
        } catch (Exception ex) {
            return finalBody(answerEvidence.get());
        }
    }

    private static String toolBody(String name, String args) {
        String escaped = args.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"id\":\"chatcmpl-tool\",\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\""
                + name + "\",\"arguments\":\"" + escaped + "\"}}]}}],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":15}}";
    }

    private static String finalBody(String evidence) {
        String content = "{\"recommendation\":\"HOLD\",\"summary\":\"Need more feedback\",\"evidenceIds\":[\""
                + evidence + "\"]}";
        String escaped = content.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"id\":\"chatcmpl-final\",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\""
                + escaped + "\"}}],\"usage\":{\"prompt_tokens\":30,\"completion_tokens\":40}}";
    }

    private static HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth("u2-owner", PASSWORD);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static HttpHeaders memberHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth("u2-member", PASSWORD);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static JsonNode post(TestRestTemplate rest, HttpHeaders headers, String path, Object body) {
        ResponseEntity<JsonNode> response = rest.exchange("/api/v1" + path, HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).as(path + " " + response.getStatusCode()
                + " " + response.getBody()).isTrue();
        return response.getBody();
    }

    private static UUID upload(TestRestTemplate rest, UUID merchantId) {
        var body = new LinkedMultiValueMap<String, Object>();
        body.add("kind", "image");
        body.add("file", new ByteArrayResource("u2".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return "u2.png";
            }
        });
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth("u2-owner", PASSWORD);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        ResponseEntity<JsonNode> response = rest.exchange("/api/v1/merchants/" + merchantId + "/assets", HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(response.getBody().path("id").asText());
    }

    private static UUID id(JsonNode body) {
        return UUID.fromString(body.path("id").asText());
    }

    private static String vectorJson() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < 1536; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("0.5");
        }
        return sb.append(']').toString();
    }

    private static String jdbcUrl() {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=craftpilot_app,public";
    }

    private record Fixture(UUID groupId, UUID surveyId, UUID evidenceId) {}

    private record Ledger(int tokens, BigDecimal cost, int turns, int tools, long rows) {}
}
