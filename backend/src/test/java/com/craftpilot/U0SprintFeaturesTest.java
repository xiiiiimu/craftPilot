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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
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

/** U0-2..U0-6 with every sprint switch turned on. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class U0SprintFeaturesTest {
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-u0";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static HttpServer openaiStub;
    private static HttpServer chatStub;
    private static final AtomicInteger chatMode = new AtomicInteger(0);
    private static final AtomicInteger chatCalls = new AtomicInteger(0);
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
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int mode = chatMode.get();
            int call = chatCalls.incrementAndGet();
            String body;
            if (request.contains("Do not change the conclusion")) {
                body = finalBody(activeEvidence.get(), "REVISE");
            } else if (mode == 1) {
                body = rawFinalBody(quote("## Findings 0\n\nThe sample should be revised. No JSON object."));
            } else if (mode == 5) {
                body = rawFinalBody(quote("{\"recommendation\":\"REVISE\",\"summary\":\"cut"));
            } else if (mode == 2 && call % 2 == 0) {
                String content = "```json\n{\"recommendation\":\"REVISE\",\"summary\":\"repaired\","
                        + "\"evidenceIds\":[\"" + activeEvidence.get() + "\"],}\n```";
                body = rawFinalBody(quote(content));
            } else if (mode == 3 && call == 1) {
                body = sixToolBody(activeRevision.get());
            } else if (mode == 4 && call % 2 == 0) {
                body = finalBody(citedMemory.get(), "HOLD");
            } else if (call % 2 == 1 && mode != 1 && mode != 5) {
                body = toolCallBody(activeRevision.get());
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

        config.add("CRAFTPILOT_JDBC_URL", U0SprintFeaturesTest::jdbcUrl);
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
        config.add("craftpilot.runtime.final-parse-repair", () -> "true");
        config.add("craftpilot.runtime.parallel-readonly-tools", () -> "true");
        config.add("craftpilot.runtime.research-memory", () -> "true");
        config.add("craftpilot.runtime.publish-research-report", () -> "true");
        config.add("craftpilot.runtime.run-event-stream", () -> "true");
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

    static UUID owner;
    static UUID merchant;
    static UUID surveyId;
    static UUID revisionId;
    static UUID evidenceId;
    static UUID activeMemory;
    static UUID revokedMemory;
    static UUID foreignMemory;

    @BeforeAll
    static void fixtures(@Autowired JdbcClient jdbc, @Autowired PasswordEncoder encoder, @Autowired MinioClient minio,
                         @Autowired TestRestTemplate rest) throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        owner = UUID.randomUUID();
        merchant = UUID.randomUUID();
        jdbc.sql("INSERT INTO principal(id,login,display_name) VALUES (:id,'u0-owner','U0 Owner')")
                .param("id", owner).update();
        jdbc.sql("INSERT INTO merchant(id,name) VALUES (:id,'U0 Merchant')").param("id", merchant).update();
        jdbc.sql("INSERT INTO merchant_member(merchant_id,principal_id,role_code) VALUES (:m,:p,'OWNER')")
                .param("m", merchant).param("p", owner).update();
        jdbc.sql("""
                INSERT INTO dev_credential(principal_id,password_hash,created_at,expires_at)
                VALUES (:p,:hash,clock_timestamp()-interval '1 day', clock_timestamp() + interval '1 day')
                """).param("p", owner).param("hash", encoder.encode(PASSWORD)).update();
    }

    @Test
    void sprintSwitchesCoverRepairMemoryReportStreamAndParallelTools() throws Exception {
        UUID groupId = UUID.fromString(post("/merchants/" + merchant + "/groups", Map.of("name", "U0Room"))
                .getBody().path("id").asText());
        UUID campaign = UUID.fromString(post("/merchants/" + merchant + "/campaigns", Map.of("name", "U0Camp"))
                .getBody().path("id").asText());
        UUID style = UUID.fromString(post("/merchants/" + merchant + "/campaigns/" + campaign + "/styles",
                Map.of("name", "Shirt", "category", "wear")).getBody().path("id").asText());
        UUID asset = uploadAsset();
        revisionId = UUID.fromString(post("/merchants/" + merchant + "/styles/" + style + "/revisions", Map.of(
                "assetIds", List.of(asset),
                "bomItems", List.of(Map.of("lineNo", 1, "materialCode", "FAB-9", "materialName", "Cotton",
                        "quantity", 1, "unit", "m", "costGap", true)),
                "notes", "v1")).getBody().path("id").asText());
        surveyId = UUID.fromString(post("/merchants/" + merchant + "/groups/" + groupId + "/surveys",
                Map.of("revisionIds", List.of(revisionId))).getBody().path("id").asText());
        post("/merchants/" + merchant + "/groups/" + groupId + "/messages", Map.of(
                "clientMsgId", UUID.randomUUID(),
                "text", "喜欢面料 FAB-9",
                "card", Map.of("revisionId", revisionId)));
        evidenceId = jdbc.sql("""
                SELECT id FROM evidence_ref WHERE merchant_id = :m AND survey_id = :s ORDER BY seq LIMIT 1
                """).param("m", merchant).param("s", surveyId).query(UUID.class).single();
        activeRevision.set(revisionId.toString());
        activeEvidence.set(evidenceId.toString());

        activeMemory = insertMemory(merchant, owner, "ACTIVE", "该店顾客对价格敏感");
        revokedMemory = insertMemory(merchant, owner, "REVOKED", "已撤销的记忆不应注入");
        UUID otherOwner = UUID.randomUUID();
        UUID otherMerchant = UUID.randomUUID();
        jdbc.sql("INSERT INTO principal(id,login,display_name) VALUES (:id,'u0-other','Other')")
                .param("id", otherOwner).update();
        jdbc.sql("INSERT INTO merchant(id,name) VALUES (:id,'OtherU0')").param("id", otherMerchant).update();
        jdbc.sql("INSERT INTO merchant_member(merchant_id,principal_id,role_code) VALUES (:m,:p,'OWNER')")
                .param("m", otherMerchant).param("p", otherOwner).update();
        jdbc.sql("""
                INSERT INTO dev_credential(principal_id,password_hash,created_at,expires_at)
                VALUES (:p,:h,clock_timestamp()-interval '1 day', clock_timestamp() + interval '1 day')
                """).param("p", otherOwner).param("h", encoder.encode(PASSWORD)).update();
        foreignMemory = insertMemory(otherMerchant, otherOwner, "ACTIVE", "其他商家的记忆");

        chatMode.set(0);
        chatCalls.set(0);
        UUID runId = startRun("memory and report");
        worker.claimAndRun(1);
        JsonNode run = get("/merchants/" + merchant + "/runtime/runs/" + runId).getBody();
        assertThat(run.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM research_report WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", runId).query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM merchant_decision WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", runId).query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT recommendation FROM merchant_decision WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", runId).query(String.class).single()).isEqualTo("REVISE");
        String snapshot = jdbc.sql("""
                SELECT messages_json::text FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).single();
        assertThat(snapshot).contains(activeMemory.toString()).contains("该店顾客对价格敏感");
        assertThat(snapshot).doesNotContain(revokedMemory.toString()).doesNotContain("已撤销的记忆不应注入");
        assertThat(snapshot).doesNotContain(foreignMemory.toString()).doesNotContain("其他商家的记忆");
        String layers = jdbc.sql("""
                SELECT layers_json::text FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).single();
        assertThat(layers).contains(activeMemory.toString()).doesNotContain(revokedMemory.toString());

        // retry/handoff must not duplicate the report
        assertThat(jdbc.sql("SELECT id FROM research_report WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", runId).query(UUID.class).single()).isNotNull();

        ResponseEntity<String> stream = rest.withBasicAuth("u0-owner", PASSWORD).getForEntity(
                "/api/v1/merchants/" + merchant + "/runtime/runs/" + runId + "/stream", String.class);
        assertThat(stream.getStatusCode().is2xxSuccessful()).isTrue();
        String body = stream.getBody() == null ? "" : stream.getBody();
        assertThat(body).contains("TURN_STARTED").contains("TOOL_CALL").contains("TOOL_RESULT")
                .contains("FINAL_ANSWER");
        String firstId = firstEventId(body);
        HttpHeaders resume = new HttpHeaders();
        resume.setBasicAuth("u0-owner", PASSWORD);
        resume.set("Last-Event-ID", firstId);
        ResponseEntity<String> resumed = rest.exchange(
                "/api/v1/merchants/" + merchant + "/runtime/runs/" + runId + "/stream",
                HttpMethod.GET, new HttpEntity<>(resume), String.class);
        assertThat(resumed.getBody() == null ? "" : resumed.getBody()).doesNotContain("id:" + firstId + "\n")
                .doesNotContain("id:" + firstId + "\r");

        assertThat(rest.getForEntity("/api/v1/merchants/" + merchant + "/runtime/runs/" + runId + "/stream",
                String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        ResponseEntity<String> cross = rest.withBasicAuth("u0-other", PASSWORD).getForEntity(
                "/api/v1/merchants/" + merchant + "/runtime/runs/" + runId + "/stream", String.class);
        assertThat(cross.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        chatMode.set(2);
        chatCalls.set(0);
        UUID repaired = startRun("trailing comma");
        worker.claimAndRun(1);
        assertThat(get("/merchants/" + merchant + "/runtime/runs/" + repaired).getBody().path("status").asText())
                .isEqualTo("SUCCEEDED");

        chatMode.set(1);
        chatCalls.set(0);
        UUID noConclusion = startRun("markdown without conclusion word");
        worker.claimAndRun(1);
        assertThat(jdbc.sql("SELECT status FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", noConclusion).query(String.class).single())
                .isEqualTo("FAILED");
        assertThat(jdbc.sql("SELECT terminal_reason FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", noConclusion).query(String.class).single())
                .isEqualTo("FINAL_PARSE_FAILED");
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM runtime_event WHERE merchant_id = :m AND run_id = :r
                  AND event_type = 'FINAL_PARSE_REPAIR'
                """).param("m", merchant).param("r", noConclusion).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM research_report WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", noConclusion).query(Long.class).single()).isZero();

        chatMode.set(5);
        chatCalls.set(0);
        UUID repairedByModel = startRun("model repair");
        worker.claimAndRun(1);
        assertThat(get("/merchants/" + merchant + "/runtime/runs/" + repairedByModel).getBody().path("status").asText())
                .isEqualTo("SUCCEEDED");
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM runtime_event WHERE merchant_id = :m AND run_id = :r
                  AND event_type = 'FINAL_PARSE_REPAIR'
                """).param("m", merchant).param("r", repairedByModel).query(Long.class).single()).isEqualTo(1L);

        chatMode.set(4);
        chatCalls.set(0);
        citedMemory.set(activeMemory.toString());
        UUID cited = startRun("memory id as evidence");
        worker.claimAndRun(1);
        assertThat(jdbc.sql("SELECT terminal_reason FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", cited).query(String.class).single())
                .isEqualTo("EVIDENCE_VALIDATION_FAILED");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM research_report WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", cited).query(Long.class).single()).isZero();

        chatMode.set(3);
        chatCalls.set(0);
        long started = System.nanoTime();
        UUID parallel = startRun("six searches");
        worker.claimAndRun(1);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        assertThat(get("/merchants/" + merchant + "/runtime/runs/" + parallel).getBody().path("status").asText())
                .isEqualTo("SUCCEEDED");
        List<Integer> ordinals = jdbc.sql("""
                SELECT ordinal FROM tool_invocation WHERE merchant_id = :m AND run_id = :r ORDER BY ordinal
                """).param("m", merchant).param("r", parallel).query(Integer.class).list();
        assertThat(ordinals).containsExactly(0, 1, 2, 3, 4, 5);
        FilesNote.parallelMs = elapsedMs;

        // second publish of the same run is a no-op at the service level; counts stay 1
        assertThat(jdbc.sql("SELECT COUNT(*) FROM research_report WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", runId).query(Long.class).single()).isEqualTo(1L);
    }

    static final class FilesNote {
        static long parallelMs;
    }

    private UUID insertMemory(UUID merchantId, UUID actor, String status, String summary) {
        UUID proposal = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO memory_proposal
                (merchant_id, id, scope_type, scope_key, summary, content_hash, evidence_ids, status, created_by)
                VALUES (:m, :id, 'MERCHANT', :key, :summary, 'hash', '[]'::jsonb, 'PUBLISHED', :actor)
                """).param("m", merchantId).param("id", proposal).param("key", merchantId.toString())
                .param("summary", summary).param("actor", actor).update();
        UUID entry = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO memory_entry
                (merchant_id, id, proposal_id, scope_type, scope_key, summary, content_hash, evidence_ids,
                 version, status, published_by)
                VALUES (:m, :id, :proposal, 'MERCHANT', :key, :summary, 'hash', '[]'::jsonb, 1, :status, :actor)
                """).param("m", merchantId).param("id", entry).param("proposal", proposal)
                .param("key", merchantId.toString()).param("summary", summary).param("status", status)
                .param("actor", actor).update();
        return entry;
    }

    private UUID startRun(String objective) {
        HttpHeaders headers = authHeaders();
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<JsonNode> created = rest.exchange(
                "/api/v1/merchants/" + merchant + "/surveys/" + surveyId + "/tickets", HttpMethod.POST,
                new HttpEntity<>(Map.of("revisionIds", List.of(revisionId), "objective", objective), headers),
                JsonNode.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        return UUID.fromString(created.getBody().path("runId").asText());
    }

    private static String firstEventId(String body) {
        for (String line : body.split("\\R")) {
            if (line.startsWith("id:")) {
                return line.substring(3).trim();
            }
        }
        return "0";
    }

    private ResponseEntity<JsonNode> post(String path, Object body) {
        return rest.exchange("/api/v1" + path, HttpMethod.POST, new HttpEntity<>(body, authHeaders()), JsonNode.class);
    }

    private ResponseEntity<JsonNode> get(String path) {
        return rest.withBasicAuth("u0-owner", PASSWORD).getForEntity("/api/v1" + path, JsonNode.class);
    }

    private HttpHeaders authHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth("u0-owner", PASSWORD);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private UUID uploadAsset() {
        var body = new LinkedMultiValueMap<String, Object>();
        body.add("kind", "image");
        body.add("file", new ByteArrayResource("u0-img".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return "u0.png";
            }
        });
        HttpHeaders headers = authHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        var resp = rest.exchange("/api/v1/merchants/" + merchant + "/assets", HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(resp.getBody().path("id").asText());
    }

    private static String toolCallBody(String revisionId) {
        String args = "{\"revisionId\":\"" + revisionId + "\",\"query\":\"fabric FAB-9\",\"topK\":5}";
        String argsEscaped = args.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"id\":\"chatcmpl-tool\",\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"evidence_search\",\"arguments\":\""
                + argsEscaped + "\"}}]}}],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":15}}";
    }

    private static String sixToolBody(String revisionId) {
        StringBuilder calls = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            if (i > 0) {
                calls.append(',');
            }
            String args = "{\"revisionId\":\"" + revisionId + "\",\"query\":\"fabric " + i + "\",\"topK\":5}";
            String argsEscaped = args.replace("\\", "\\\\").replace("\"", "\\\"");
            calls.append("{\"id\":\"call_").append(i).append("\",\"type\":\"function\",\"function\":{\"name\":\"evidence_search\",\"arguments\":\"")
                    .append(argsEscaped).append("\"}}");
        }
        return "{\"id\":\"chatcmpl-tool\",\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":["
                + calls + "]}}],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":15}}";
    }

    private static String finalBody(String evidenceId, String recommendation) {
        String content = "{\"recommendation\":\"" + recommendation
                + "\",\"summary\":\"Fabric feedback supports revise\",\"evidenceIds\":[\"" + evidenceId + "\"]}";
        return rawFinalBody(quote(content));
    }

    private static String rawFinalBody(String contentJson) {
        return "{\"id\":\"chatcmpl-final\",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":"
                + contentJson + "}}],\"usage\":{\"prompt_tokens\":30,\"completion_tokens\":40}}";
    }

    private static String quote(String content) {
        return "\"" + content.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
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
