package com.craftpilot;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.decision.MerchantDecisionService;
import com.craftpilot.memory.MemoryService;
import com.craftpilot.runtime.trigger.TriggerService;
import com.craftpilot.runtime.worker.RunWorker;
import com.craftpilot.runtime.workflow.SupervisorLoop;
import com.craftpilot.survey.SurveyService;
import com.sun.net.httpserver.HttpServer;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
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

/** U1 acceptance: report and decision, memory proposal, research memory, survey-close trigger, worker pools. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class U1BusinessLoopTest {
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-u1";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static HttpServer openaiStub;
    private static HttpServer chatStub;
    private static final AtomicInteger chatMode = new AtomicInteger();
    private static final AtomicInteger chatCalls = new AtomicInteger();
    private static final AtomicReference<String> activeRevision = new AtomicReference<>();
    private static final AtomicReference<String> activeEvidence = new AtomicReference<>();
    private static final AtomicReference<String> citedMemory = new AtomicReference<>();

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
            exchange.getRequestBody().readAllBytes();
            int call = chatCalls.incrementAndGet();
            int mode = chatMode.get();
            String body;
            if (call % 2 == 1) {
                body = toolCallBody(activeRevision.get());
            } else if (mode == 2) {
                body = finalBody(UUID.randomUUID().toString(), "REVISE");
            } else if (mode == 3) {
                body = finalBody(citedMemory.get(), "HOLD");
            } else {
                body = finalBody(activeEvidence.get(), "REVISE");
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        chatStub.start();
        config.add("CRAFTPILOT_JDBC_URL", U1BusinessLoopTest::jdbcUrl);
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
    @Autowired MerchantDecisionService decisions;
    @Autowired TriggerService triggers;
    @Autowired SurveyService surveys;
    @Autowired SupervisorLoop supervisor;
    @Autowired MemoryService memory;

    static UUID owner;
    static UUID merchant;
    static UUID groupId;
    static UUID surveyId;
    static UUID revisionId;
    static UUID evidenceId;
    static UUID confirmedRun;
    static UUID activeMemory;

    @BeforeAll
    static void fixtures(@Autowired JdbcClient jdbc, @Autowired PasswordEncoder encoder, @Autowired MinioClient minio,
                         @Autowired TestRestTemplate rest) throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        owner = UUID.randomUUID();
        merchant = UUID.randomUUID();
        jdbc.sql("INSERT INTO principal(id,login,display_name) VALUES (:id,'u1-owner','U1')").param("id", owner).update();
        jdbc.sql("INSERT INTO merchant(id,name) VALUES (:id,'U1 Merchant')").param("id", merchant).update();
        jdbc.sql("INSERT INTO merchant_member(merchant_id,principal_id,role_code) VALUES (:m,:p,'OWNER')")
                .param("m", merchant).param("p", owner).update();
        jdbc.sql("""
                INSERT INTO dev_credential(principal_id,password_hash,created_at,expires_at)
                VALUES (:p,:hash,clock_timestamp()-interval '1 day', clock_timestamp() + interval '1 day')
                """).param("p", owner).param("hash", encoder.encode(PASSWORD)).update();
        HttpHeaders headers = headers();
        groupId = id(post(rest, headers, "/merchants/" + merchant + "/groups", Map.of("name", "U1Room")));
        UUID campaign = id(post(rest, headers, "/merchants/" + merchant + "/campaigns", Map.of("name", "U1Camp")));
        UUID style = id(post(rest, headers, "/merchants/" + merchant + "/campaigns/" + campaign + "/styles",
                Map.of("name", "Shirt", "category", "wear")));
        UUID asset = upload(rest, merchant);
        revisionId = id(post(rest, headers, "/merchants/" + merchant + "/styles/" + style + "/revisions", Map.of(
                "assetIds", List.of(asset),
                "bomItems", List.of(Map.of("lineNo", 1, "materialCode", "FAB-9", "materialName", "Cotton",
                        "quantity", 1, "unit", "m", "costGap", true)),
                "notes", "v1")));
        surveyId = id(post(rest, headers, "/merchants/" + merchant + "/groups/" + groupId + "/surveys",
                Map.of("revisionIds", List.of(revisionId))));
        post(rest, headers, "/merchants/" + merchant + "/groups/" + groupId + "/messages", Map.of(
                "clientMsgId", UUID.randomUUID(), "text", "喜欢面料 FAB-9", "card", Map.of("revisionId", revisionId)));
        evidenceId = jdbc.sql("""
                SELECT id FROM evidence_ref WHERE merchant_id = :m AND survey_id = :s ORDER BY seq LIMIT 1
                """).param("m", merchant).param("s", surveyId).query(UUID.class).single();
        activeRevision.set(revisionId.toString());
        activeEvidence.set(evidenceId.toString());
    }

    @Test
    @Order(1)
    void successfulRunPublishesOneReportAndDecisionMatchingFinalOutput() {
        chatMode.set(0);
        chatCalls.set(0);
        confirmedRun = startRun("u1 success");
        worker.claimAndRun(1);
        assertThat(status(confirmedRun)).isEqualTo("SUCCEEDED");
        assertThat(reportCount(confirmedRun)).isEqualTo(1L);
        assertThat(decisionCount(confirmedRun)).isEqualTo(1L);
        String recommendation = jdbc.sql("""
                SELECT final_output_json ->> 'recommendation' FROM agent_run
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", confirmedRun).query(String.class).single();
        assertThat(recommendation).isEqualTo("REVISE");
        assertThat(jdbc.sql("""
                SELECT recommendation FROM merchant_decision WHERE merchant_id = :m AND run_id = :r
                """).param("m", merchant).param("r", confirmedRun).query(String.class).single()).isEqualTo(recommendation);
        assertThat(jdbc.sql("""
                SELECT content_json ->> 'recommendation' FROM research_report WHERE merchant_id = :m AND run_id = :r
                """).param("m", merchant).param("r", confirmedRun).query(String.class).single()).isEqualTo(recommendation);

        decisions.publishReport(merchant, surveyId, confirmedRun, Map.of("recommendation", "REVISE"), List.of(evidenceId));
        assertThat(reportCount(confirmedRun)).isEqualTo(1L);
        UUID reportId = jdbc.sql("SELECT id FROM research_report WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", confirmedRun).query(UUID.class).single();
        decisions.requestDecision(owner, merchant, surveyId, confirmedRun, reportId, revisionId, "REVISE");
        assertThat(decisionCount(confirmedRun)).isEqualTo(1L);
    }

    @Test
    @Order(2)
    void failedRunPublishesNoReport() {
        chatMode.set(2);
        chatCalls.set(0);
        UUID failed = startRun("u1 failed");
        worker.claimAndRun(1);
        assertThat(status(failed)).isEqualTo("FAILED");
        assertThat(reportCount(failed)).isZero();
        assertThat(decisionCount(failed)).isZero();
    }

    @Test
    @Order(3)
    void confirmationProposesMemoryFromThePublishedReportOnly() {
        assertThat(proposalCount(confirmedRun)).isZero();
        UUID decisionId = decisionId(confirmedRun);
        var confirmed = decide(decisionId, "CONFIRMED", "merchant-note-must-not-enter-memory", 0);
        assertThat(confirmed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(proposalCount(confirmedRun)).isEqualTo(1L);
        String summary = jdbc.sql("""
                SELECT summary FROM memory_proposal WHERE merchant_id = :m AND run_id = :r
                """).param("m", merchant).param("r", confirmedRun).query(String.class).single();
        String reportSummary = jdbc.sql("""
                SELECT content_json ->> 'summary' FROM research_report WHERE merchant_id = :m AND run_id = :r
                """).param("m", merchant).param("r", confirmedRun).query(String.class).single();
        assertThat(summary).contains("REVISE").contains(reportSummary).contains("CONFIRMED");
        assertThat(summary).doesNotContain("merchant-note-must-not-enter-memory");
        assertThat(jdbc.sql("""
                SELECT status FROM memory_proposal WHERE merchant_id = :m AND run_id = :r
                """).param("m", merchant).param("r", confirmedRun).query(String.class).single()).isEqualTo("PROPOSED");
        assertThat(jdbc.sql("""
                SELECT decision_id FROM memory_proposal WHERE merchant_id = :m AND run_id = :r
                """).param("m", merchant).param("r", confirmedRun).query(UUID.class).single()).isEqualTo(decisionId);
        memory.proposeFromPublishedReport(owner, merchant, surveyId, confirmedRun, decisionId,
                "HOLD", "a different summary must not create a second proposal", List.of(evidenceId));
        assertThat(proposalCount(confirmedRun)).isEqualTo(1L);
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM memory_proposal WHERE merchant_id = :m AND decision_id = :d
                """).param("m", merchant).param("d", decisionId).query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    @Order(4)
    void rejectedAndExpiredDecisionsProposeNothing() {
        chatMode.set(0);
        chatCalls.set(0);
        UUID rejectedRun = startRun("u1 reject");
        worker.claimAndRun(1);
        assertThat(status(rejectedRun)).isEqualTo("SUCCEEDED");
        assertThat(proposalCount(rejectedRun)).isZero();
        var rejected = decide(decisionId(rejectedRun), "REJECTED", "no", 0);
        assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(proposalCount(rejectedRun)).isZero();

        chatCalls.set(0);
        UUID expiredRun = startRun("u1 expire");
        worker.claimAndRun(1);
        UUID expiredDecision = decisionId(expiredRun);
        jdbc.sql("""
                UPDATE merchant_decision SET status = 'EXPIRED'
                WHERE merchant_id = :m AND id = :id AND status = 'PENDING'
                """).param("m", merchant).param("id", expiredDecision).update();
        var late = decide(expiredDecision, "CONFIRMED", "late", 0);
        assertThat(late.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(proposalCount(expiredRun)).isZero();
    }

    @Test
    @Order(5)
    void researchMemorySkipsRevokedAndForeignEntriesAndRejectsMemoryCitations() {
        activeMemory = insertMemory(merchant, owner, "ACTIVE", "该店顾客对价格敏感");
        UUID revoked = insertMemory(merchant, owner, "REVOKED", "已撤销的记忆不应注入");
        UUID otherOwner = UUID.randomUUID();
        UUID otherMerchant = UUID.randomUUID();
        jdbc.sql("INSERT INTO principal(id,login,display_name) VALUES (:id,'u1-other','Other')")
                .param("id", otherOwner).update();
        jdbc.sql("INSERT INTO merchant(id,name) VALUES (:id,'OtherU1')").param("id", otherMerchant).update();
        jdbc.sql("INSERT INTO merchant_member(merchant_id,principal_id,role_code) VALUES (:m,:p,'OWNER')")
                .param("m", otherMerchant).param("p", otherOwner).update();
        UUID foreign = insertMemory(otherMerchant, otherOwner, "ACTIVE", "其他商家的记忆");

        chatMode.set(0);
        chatCalls.set(0);
        UUID runId = startRun("u1 memory");
        worker.claimAndRun(1);
        assertThat(status(runId)).isEqualTo("SUCCEEDED");
        String snapshot = jdbc.sql("""
                SELECT messages_json::text FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).single();
        assertThat(snapshot).contains(activeMemory.toString()).contains("该店顾客对价格敏感");
        assertThat(snapshot).doesNotContain(revoked.toString()).doesNotContain("已撤销的记忆不应注入");
        assertThat(snapshot).doesNotContain(foreign.toString()).doesNotContain("其他商家的记忆");
        String layers = jdbc.sql("""
                SELECT layers_json::text FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).single();
        assertThat(layers).contains(activeMemory.toString())
                .doesNotContain(revoked.toString())
                .doesNotContain(foreign.toString());
        assertThat(jdbc.sql("""
                SELECT (layers_json->>'memoryTruncatedCount')::int FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(Integer.class).single()).isZero();

        chatMode.set(3);
        chatCalls.set(0);
        citedMemory.set(activeMemory.toString());
        UUID cited = startRun("u1 cite memory");
        worker.claimAndRun(1);
        assertThat(jdbc.sql("SELECT terminal_reason FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", cited).query(String.class).single())
                .isEqualTo("EVIDENCE_VALIDATION_FAILED");
        assertThat(reportCount(cited)).isZero();
    }

    @Test
    @Order(6)
    void researchMemoryCapsByItemCountPrefersSurveyScopeAndRecordsTruncation() {
        jdbc.sql("UPDATE memory_entry SET status = 'REVOKED' WHERE merchant_id = :m AND status = 'ACTIVE'")
                .param("m", merchant).update();
        UUID surveyScoped = insertMemory(merchant, owner, "ACTIVE", "调查范围记忆",
                "SURVEY", surveyId.toString(), java.time.OffsetDateTime.parse("2026-01-01T00:00:00Z"));
        List<UUID> merchantMemories = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) {
            merchantMemories.add(insertMemory(merchant, owner, "ACTIVE", "商家记忆-" + i,
                    "MERCHANT", merchant.toString(),
                    java.time.OffsetDateTime.parse("2026-02-0" + (i + 1) + "T00:00:00Z")));
        }
        chatMode.set(0);
        chatCalls.set(0);
        UUID runId = startRun("u1 memory cap");
        worker.claimAndRun(1);
        assertThat(status(runId)).isEqualTo("SUCCEEDED");
        String snapshot = jdbc.sql("""
                SELECT messages_json::text FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).single();
        assertThat(snapshot).contains(surveyScoped.toString()).contains("调查范围记忆");
        // Default max-items=5: survey-scoped first, then newest merchant memories (Feb 6..3), drop Feb 2..1
        assertThat(snapshot).contains(merchantMemories.get(5).toString())
                .contains(merchantMemories.get(4).toString())
                .contains(merchantMemories.get(3).toString())
                .contains(merchantMemories.get(2).toString());
        assertThat(snapshot).doesNotContain(merchantMemories.get(1).toString())
                .doesNotContain(merchantMemories.get(0).toString());
        String layers = jdbc.sql("""
                SELECT layers_json::text FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).single();
        assertThat(layers).contains(surveyScoped.toString())
                .doesNotContain(merchantMemories.get(0).toString())
                .doesNotContain(merchantMemories.get(1).toString());
        assertThat(jdbc.sql("""
                SELECT (layers_json->>'memoryTruncatedCount')::int FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(Integer.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("""
                SELECT jsonb_array_length(layers_json->'memoryIds') FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(Integer.class).single()).isEqualTo(5);
    }

    @Test
    @Order(7)
    void closingASurveyCreatesOneNonManualTicketAndLateTriggerIsRecorded() {
        closeSurvey(surveyId);
        assertThat(closingTicketCount(surveyId)).isEqualTo(1L);
        assertThat(jdbc.sql("""
                SELECT e.source_type FROM ticket t
                JOIN source_event e ON e.merchant_id = t.merchant_id AND e.id = t.source_event_id
                WHERE t.merchant_id = :m AND t.survey_id = :s AND e.source_type <> 'MANUAL'
                """).param("m", merchant).param("s", surveyId).query(String.class).list())
                .containsExactly("SURVEY_CLOSING");
        closeSurvey(surveyId);
        triggers.triggerSurveyClosing(merchant, surveyId, owner);
        assertThat(closingTicketCount(surveyId)).isEqualTo(1L);

        jdbc.sql("""
                UPDATE survey_session SET status = 'CLOSED', closed_at = clock_timestamp()
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", surveyId).update();
        assertThat(triggers.triggerSurveyClosing(merchant, surveyId, owner)).isNull();
        assertThat(closingTicketCount(surveyId)).isEqualTo(1L);
        assertThat(jdbc.sql("""
                SELECT reason_code FROM trigger_evaluation
                WHERE merchant_id = :m AND survey_id = :s
                ORDER BY created_at DESC LIMIT 1
                """).param("m", merchant).param("s", surveyId).query(String.class).single())
                .isEqualTo("SURVEY_WINDOW_CLOSED");
    }

    @Test
    @Order(8)
    void missingSubscriptionAndClosedWindowAreRejectedAndRecorded() {
        UUID group = id(post(rest, headers(), "/merchants/" + merchant + "/groups", Map.of("name", "U1NoSub")));
        UUID survey = id(post(rest, headers(), "/merchants/" + merchant + "/groups/" + group + "/surveys",
                Map.of("revisionIds", List.of(revisionId))));
        jdbc.sql("""
                UPDATE subscription SET status = 'REVOKED'
                WHERE merchant_id = :m AND survey_id = :s
                """).param("m", merchant).param("s", survey).update();
        closeSurvey(survey);
        assertThat(closingTicketCount(survey)).isZero();
        assertThat(latestReason(survey)).isEqualTo("NO_ACTIVE_SUBSCRIPTION");
        assertThat(jdbc.sql("SELECT status FROM survey_session WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", survey).query(String.class).single()).isEqualTo("CLOSING");
        assertThat(jdbc.sql("SELECT status FROM survey_session WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", survey).query(String.class).single()).isEqualTo("CLOSING");

        UUID windowGroup = id(post(rest, headers(), "/merchants/" + merchant + "/groups", Map.of("name", "U1Window")));
        UUID windowSurvey = id(post(rest, headers(), "/merchants/" + merchant + "/groups/" + windowGroup + "/surveys",
                Map.of("revisionIds", List.of(revisionId))));
        jdbc.sql("""
                UPDATE survey_session
                SET status = 'CLOSING', closing_deadline_at = clock_timestamp() - interval '1 second'
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", windowSurvey).update();
        assertThat(triggers.triggerSurveyClosing(merchant, windowSurvey, owner)).isNull();
        assertThat(closingTicketCount(windowSurvey)).isZero();
        assertThat(latestReason(windowSurvey)).isEqualTo("SURVEY_WINDOW_CLOSED");

        UUID dueGroup = id(post(rest, headers(), "/merchants/" + merchant + "/groups", Map.of("name", "U1Due")));
        UUID dueSurvey = id(post(rest, headers(), "/merchants/" + merchant + "/groups/" + dueGroup + "/surveys",
                Map.of("revisionIds", List.of(revisionId))));
        jdbc.sql("""
                UPDATE survey_session SET intake_until = clock_timestamp() - interval '1 second'
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", dueSurvey).update();
        surveys.advanceDueSurveys(merchant, dueGroup);
        assertThat(closingTicketCount(dueSurvey)).isEqualTo(1L);
        surveys.advanceDueSurveys(merchant, dueGroup);
        assertThat(closingTicketCount(dueSurvey)).isEqualTo(1L);
    }

    @Test
    @Order(9)
    void workerPoolDefaultsToOneAndSupervisorUsesASharedBoundedPool() {
        assertThat(worker.workerThreads()).isEqualTo(1);
        assertThat(supervisor.supervisorPoolSize()).isGreaterThanOrEqualTo(2);
        assertThat(supervisor.supervisorPoolBounded()).isTrue();
        assertThat(supervisor.supervisorPool()).isSameAs(supervisor.supervisorPool());
        assertThat(supervisor.supervisorPool().isShutdown()).isFalse();
        assertThat(supervisor.supervisorCallerRunsWhenSaturated()).isTrue();
    }

    @Test
    @Order(10)
    void rejectedOrFailedClosingTriggerLeavesSurveyClosingAndCommitted() {
        UUID rejectedGroup = id(post(rest, headers(), "/merchants/" + merchant + "/groups", Map.of("name", "U1RejectCommit")));
        UUID rejectedSurvey = id(post(rest, headers(), "/merchants/" + merchant + "/groups/" + rejectedGroup + "/surveys",
                Map.of("revisionIds", List.of(revisionId))));
        jdbc.sql("""
                UPDATE subscription SET status = 'REVOKED'
                WHERE merchant_id = :m AND survey_id = :s
                """).param("m", merchant).param("s", rejectedSurvey).update();
        closeSurvey(rejectedSurvey);
        assertThat(jdbc.sql("SELECT status FROM survey_session WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", rejectedSurvey).query(String.class).single()).isEqualTo("CLOSING");
        assertThat(closingTicketCount(rejectedSurvey)).isZero();
        assertThat(latestReason(rejectedSurvey)).isEqualTo("NO_ACTIVE_SUBSCRIPTION");

        UUID failedGroup = id(post(rest, headers(), "/merchants/" + merchant + "/groups", Map.of("name", "U1FailCommit")));
        UUID failedSurvey = id(post(rest, headers(), "/merchants/" + merchant + "/groups/" + failedGroup + "/surveys",
                Map.of("revisionIds", List.of(revisionId))));
        jdbc.sql("""
                CREATE OR REPLACE FUNCTION u1_fail_closing_ticket() RETURNS trigger AS $$
                BEGIN
                  RAISE EXCEPTION 'forced closing trigger failure';
                END;
                $$ LANGUAGE plpgsql
                """).update();
        jdbc.sql("""
                CREATE TRIGGER u1_fail_closing_ticket
                BEFORE INSERT ON ticket
                FOR EACH ROW
                WHEN (NEW.objective = 'Research survey feedback')
                EXECUTE FUNCTION u1_fail_closing_ticket()
                """).update();
        try {
            closeSurvey(failedSurvey);
            assertThat(jdbc.sql("SELECT status FROM survey_session WHERE merchant_id = :m AND id = :id")
                    .param("m", merchant).param("id", failedSurvey).query(String.class).single()).isEqualTo("CLOSING");
            assertThat(closingTicketCount(failedSurvey)).isZero();
            assertThat(jdbc.sql("SELECT status FROM survey_session WHERE merchant_id = :m AND id = :id")
                    .param("m", merchant).param("id", failedSurvey).query(String.class).single()).isEqualTo("CLOSING");
        } finally {
            jdbc.sql("DROP TRIGGER IF EXISTS u1_fail_closing_ticket ON ticket").update();
            jdbc.sql("DROP FUNCTION IF EXISTS u1_fail_closing_ticket()").update();
        }
    }

    @Test
    @Order(11)
    void saturatedSupervisorPoolRunsTheRejectedTaskOnTheCallerThread() throws Exception {
        ThreadPoolExecutor pool = supervisor.supervisorExecutor();
        int size = pool.getCorePoolSize();
        int capacity = pool.getQueue().remainingCapacity() + pool.getQueue().size();
        CountDownLatch started = new CountDownLatch(size);
        CountDownLatch release = new CountDownLatch(1);
        try {
            for (int i = 0; i < size; i++) {
                pool.execute(() -> {
                    started.countDown();
                    await(release);
                });
            }
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < capacity; i++) {
                pool.execute(() -> await(release));
            }
            assertThat(pool.getQueue().remainingCapacity()).isZero();
            AtomicReference<String> runner = new AtomicReference<>();
            String caller = Thread.currentThread().getName();
            Future<?> overflow = pool.submit(() -> runner.set(Thread.currentThread().getName()));
            assertThat(overflow.isDone()).isTrue();
            assertThat(runner.get()).isEqualTo(caller);
            assertThat(overflow.get(1, TimeUnit.SECONDS)).isNull();
        } finally {
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((pool.getActiveCount() > 0 || !pool.getQueue().isEmpty()) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
        }
        assertThat(pool.isShutdown()).isFalse();
        assertThat(pool.getQueue()).isEmpty();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private UUID startRun(String objective) {
        HttpHeaders headers = headers();
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<JsonNode> created = rest.exchange(
                "/api/v1/merchants/" + merchant + "/surveys/" + surveyId + "/tickets", HttpMethod.POST,
                new HttpEntity<>(Map.of("revisionIds", List.of(revisionId), "objective", objective), headers),
                JsonNode.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        return UUID.fromString(created.getBody().path("runId").asText());
    }

    private void closeSurvey(UUID survey) {
        HttpHeaders headers = headers();
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<JsonNode> closed = rest.exchange(
                "/api/v1/merchants/" + merchant + "/surveys/" + survey + "/close", HttpMethod.POST,
                new HttpEntity<>(null, headers), JsonNode.class);
        assertThat(closed.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<JsonNode> decide(UUID decisionId, String choice, String note, long version) {
        return rest.exchange("/api/v1/merchants/" + merchant + "/runtime/decisions/" + decisionId + "/decide",
                HttpMethod.POST, new HttpEntity<>(Map.of("choice", choice, "note", note, "expectedVersion", version),
                        headers()), JsonNode.class);
    }

    private String status(UUID runId) {
        return jdbc.sql("SELECT status FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", runId).query(String.class).single();
    }

    private long reportCount(UUID runId) {
        return jdbc.sql("SELECT COUNT(*) FROM research_report WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", runId).query(Long.class).single();
    }

    private long decisionCount(UUID runId) {
        return jdbc.sql("SELECT COUNT(*) FROM merchant_decision WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", runId).query(Long.class).single();
    }

    private long proposalCount(UUID runId) {
        return jdbc.sql("SELECT COUNT(*) FROM memory_proposal WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", runId).query(Long.class).single();
    }

    private UUID decisionId(UUID runId) {
        return jdbc.sql("SELECT id FROM merchant_decision WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", runId).query(UUID.class).single();
    }

    private long closingTicketCount(UUID survey) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM ticket t
                JOIN source_event e ON e.merchant_id = t.merchant_id AND e.id = t.source_event_id
                WHERE t.merchant_id = :m AND t.survey_id = :s AND e.source_type = 'SURVEY_CLOSING'
                """).param("m", merchant).param("s", survey).query(Long.class).single();
    }

    private String latestReason(UUID survey) {
        return jdbc.sql("""
                SELECT reason_code FROM trigger_evaluation
                WHERE merchant_id = :m AND survey_id = :s
                ORDER BY created_at DESC LIMIT 1
                """).param("m", merchant).param("s", survey).query(String.class).single();
    }

    private UUID insertMemory(UUID merchantId, UUID actor, String status, String summary) {
        return insertMemory(merchantId, actor, status, summary, "MERCHANT", merchantId.toString(), null);
    }

    private UUID insertMemory(UUID merchantId, UUID actor, String status, String summary,
                              String scopeType, String scopeKey, java.time.OffsetDateTime publishedAt) {
        UUID proposal = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO memory_proposal
                (merchant_id, id, scope_type, scope_key, summary, content_hash, evidence_ids, status, created_by)
                VALUES (:m, :id, :stype, :skey, :summary, 'hash', '[]'::jsonb, 'PUBLISHED', :actor)
                """).param("m", merchantId).param("id", proposal).param("stype", scopeType)
                .param("skey", scopeKey).param("summary", summary).param("actor", actor).update();
        UUID entry = UUID.randomUUID();
        if (publishedAt == null) {
            jdbc.sql("""
                    INSERT INTO memory_entry
                    (merchant_id, id, proposal_id, scope_type, scope_key, summary, content_hash, evidence_ids,
                     version, status, published_by)
                    VALUES (:m, :id, :proposal, :stype, :skey, :summary, 'hash', '[]'::jsonb, 1, :status, :actor)
                    """).param("m", merchantId).param("id", entry).param("proposal", proposal)
                    .param("stype", scopeType).param("skey", scopeKey).param("summary", summary)
                    .param("status", status).param("actor", actor).update();
        } else {
            jdbc.sql("""
                    INSERT INTO memory_entry
                    (merchant_id, id, proposal_id, scope_type, scope_key, summary, content_hash, evidence_ids,
                     version, status, published_by, published_at)
                    VALUES (:m, :id, :proposal, :stype, :skey, :summary, 'hash', '[]'::jsonb, 1, :status, :actor,
                            :published)
                    """).param("m", merchantId).param("id", entry).param("proposal", proposal)
                    .param("stype", scopeType).param("skey", scopeKey).param("summary", summary)
                    .param("status", status).param("actor", actor).param("published", publishedAt).update();
        }
        return entry;
    }

    private static HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth("u1-owner", PASSWORD);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static JsonNode post(TestRestTemplate rest, HttpHeaders headers, String path, Object body) {
        ResponseEntity<JsonNode> response = rest.exchange("/api/v1" + path, HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).as(path + " " + response.getStatusCode()).isTrue();
        return response.getBody();
    }

    private static UUID upload(TestRestTemplate rest, UUID merchantId) {
        var body = new LinkedMultiValueMap<String, Object>();
        body.add("kind", "image");
        body.add("file", new ByteArrayResource("u1".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return "u1.png";
            }
        });
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth("u1-owner", PASSWORD);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        ResponseEntity<JsonNode> response = rest.exchange("/api/v1/merchants/" + merchantId + "/assets", HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(response.getBody().path("id").asText());
    }

    private static UUID id(JsonNode body) {
        return UUID.fromString(body.path("id").asText());
    }

    private static String toolCallBody(String revision) {
        String args = "{\"revisionId\":\"" + revision + "\",\"query\":\"fabric FAB-9\",\"topK\":5}";
        String escaped = args.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"id\":\"chatcmpl-tool\",\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"evidence_search\",\"arguments\":\""
                + escaped + "\"}}]}}],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":15}}";
    }

    private static String finalBody(String evidence, String recommendation) {
        String content = "{\"recommendation\":\"" + recommendation
                + "\",\"summary\":\"Fabric feedback supports revise\",\"evidenceIds\":[\"" + evidence + "\"]}";
        String escaped = content.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"id\":\"chatcmpl-final\",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\""
                + escaped + "\"}}],\"usage\":{\"prompt_tokens\":30,\"completion_tokens\":40}}";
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
}
