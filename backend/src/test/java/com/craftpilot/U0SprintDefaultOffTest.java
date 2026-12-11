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

/** Default configuration keeps the accepted U0 behavior switches on. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class U0SprintDefaultOffTest {
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-u0-off";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static HttpServer openaiStub;
    private static HttpServer chatStub;
    private static final AtomicInteger chatCalls = new AtomicInteger();
    private static final AtomicReference<String> activeRevision = new AtomicReference<>();
    private static final AtomicReference<String> activeEvidence = new AtomicReference<>();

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
            StringBuilder vector = new StringBuilder("[");
            for (int i = 0; i < 1536; i++) {
                if (i > 0) {
                    vector.append(',');
                }
                vector.append("0.5");
            }
            vector.append(']');
            byte[] body = ("{\"data\":[{\"embedding\":" + vector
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
            String body;
            if (call % 2 == 1) {
                String args = "{\"revisionId\":\"" + activeRevision.get()
                        + "\",\"query\":\"fabric FAB-9\",\"topK\":5}";
                String escaped = args.replace("\\", "\\\\").replace("\"", "\\\"");
                body = "{\"id\":\"chatcmpl-tool\",\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"evidence_search\",\"arguments\":\""
                        + escaped + "\"}}]}}],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":15}}";
            } else {
                String content = "{\"recommendation\":\"REVISE\",\"summary\":\"ok\",\"evidenceIds\":[\""
                        + activeEvidence.get() + "\"]}";
                String escaped = content.replace("\\", "\\\\").replace("\"", "\\\"");
                body = "{\"id\":\"chatcmpl-final\",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\""
                        + escaped + "\"}}],\"usage\":{\"prompt_tokens\":30,\"completion_tokens\":40}}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        chatStub.start();
        config.add("CRAFTPILOT_JDBC_URL", () -> {
            String url = POSTGRES.getJdbcUrl();
            return url + (url.contains("?") ? "&" : "?") + "currentSchema=craftpilot_app,public";
        });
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

    @Test
    void defaultsPublishAReportAndOpenTheStream() throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        UUID owner = UUID.randomUUID();
        UUID merchant = UUID.randomUUID();
        jdbc.sql("INSERT INTO principal(id,login,display_name) VALUES (:id,'u0-off','Off')").param("id", owner).update();
        jdbc.sql("INSERT INTO merchant(id,name) VALUES (:id,'Off Merchant')").param("id", merchant).update();
        jdbc.sql("INSERT INTO merchant_member(merchant_id,principal_id,role_code) VALUES (:m,:p,'OWNER')")
                .param("m", merchant).param("p", owner).update();
        jdbc.sql("""
                INSERT INTO dev_credential(principal_id,password_hash,created_at,expires_at)
                VALUES (:p,:hash,clock_timestamp()-interval '1 day', clock_timestamp() + interval '1 day')
                """).param("p", owner).param("hash", encoder.encode(PASSWORD)).update();

        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth("u0-off", PASSWORD);
        headers.setContentType(MediaType.APPLICATION_JSON);
        UUID group = id(post(headers, "/merchants/" + merchant + "/groups", Map.of("name", "OffRoom")));
        UUID campaign = id(post(headers, "/merchants/" + merchant + "/campaigns", Map.of("name", "OffCamp")));
        UUID style = id(post(headers, "/merchants/" + merchant + "/campaigns/" + campaign + "/styles",
                Map.of("name", "Shirt", "category", "wear")));
        var assetBody = new LinkedMultiValueMap<String, Object>();
        assetBody.add("kind", "image");
        assetBody.add("file", new ByteArrayResource("off".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return "off.png";
            }
        });
        HttpHeaders multipart = new HttpHeaders();
        multipart.setBasicAuth("u0-off", PASSWORD);
        multipart.setContentType(MediaType.MULTIPART_FORM_DATA);
        UUID asset = UUID.fromString(rest.exchange("/api/v1/merchants/" + merchant + "/assets", HttpMethod.POST,
                new HttpEntity<>(assetBody, multipart), JsonNode.class).getBody().path("id").asText());
        UUID revision = id(post(headers, "/merchants/" + merchant + "/styles/" + style + "/revisions", Map.of(
                "assetIds", List.of(asset),
                "bomItems", List.of(Map.of("lineNo", 1, "materialCode", "FAB-9", "materialName", "Cotton",
                        "quantity", 1, "unit", "m", "costGap", true)),
                "notes", "v1")));
        UUID survey = id(post(headers, "/merchants/" + merchant + "/groups/" + group + "/surveys",
                Map.of("revisionIds", List.of(revision))));
        post(headers, "/merchants/" + merchant + "/groups/" + group + "/messages", Map.of(
                "clientMsgId", UUID.randomUUID(), "text", "喜欢面料 FAB-9", "card", Map.of("revisionId", revision)));
        UUID evidence = jdbc.sql("""
                SELECT id FROM evidence_ref WHERE merchant_id = :m AND survey_id = :s ORDER BY seq LIMIT 1
                """).param("m", merchant).param("s", survey).query(UUID.class).single();
        activeRevision.set(revision.toString());
        activeEvidence.set(evidence.toString());
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        UUID runId = UUID.fromString(rest.exchange("/api/v1/merchants/" + merchant + "/surveys/" + survey + "/tickets",
                HttpMethod.POST, new HttpEntity<>(Map.of("revisionIds", List.of(revision), "objective", "default off"),
                        headers), JsonNode.class).getBody().path("runId").asText());
        worker.claimAndRun(1);
        assertThat(rest.withBasicAuth("u0-off", PASSWORD)
                .getForEntity("/api/v1/merchants/" + merchant + "/runtime/runs/" + runId, JsonNode.class)
                .getBody().path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM research_report WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", runId).query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM merchant_decision WHERE merchant_id = :m AND run_id = :r")
                .param("m", merchant).param("r", runId).query(Long.class).single()).isEqualTo(1L);
        ResponseEntity<String> stream = rest.withBasicAuth("u0-off", PASSWORD)
                .getForEntity("/api/v1/merchants/" + merchant + "/runtime/runs/" + runId + "/stream", String.class);
        assertThat(stream.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(stream.getBody() == null ? "" : stream.getBody()).contains("FINAL_ANSWER");
        String snapshot = jdbc.sql("""
                SELECT messages_json::text FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).single();
        assertThat(snapshot).contains("Background and preferences");
    }

    private JsonNode post(HttpHeaders headers, String path, Object body) {
        return rest.exchange("/api/v1" + path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class)
                .getBody();
    }

    private static UUID id(JsonNode body) {
        return UUID.fromString(body.path("id").asText());
    }
}
