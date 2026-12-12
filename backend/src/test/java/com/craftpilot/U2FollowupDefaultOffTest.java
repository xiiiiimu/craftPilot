package com.craftpilot;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.runtime.followup.FollowupService;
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
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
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

/** U2-1: follow-up stays off by default, and the default research prompt stays version 2. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class U2FollowupDefaultOffTest {
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-u2-off";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static HttpServer openaiStub;
    private static HttpServer chatStub;
    private static final AtomicReference<String> lastRequest = new AtomicReference<>("");
    private static final AtomicReference<String> evidence = new AtomicReference<>();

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
            lastRequest.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String content = "{\"recommendation\":\"HOLD\",\"summary\":\"thin\",\"evidenceIds\":[\""
                    + evidence.get() + "\"]}";
            String escaped = content.replace("\\", "\\\\").replace("\"", "\\\"");
            byte[] bytes = ("{\"id\":\"chatcmpl-final\",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\""
                    + escaped + "\"}}],\"usage\":{\"prompt_tokens\":30,\"completion_tokens\":40}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        chatStub.start();
        config.add("CRAFTPILOT_JDBC_URL", U2FollowupDefaultOffTest::jdbcUrl);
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
    @Autowired FollowupService followups;

    @Test
    void defaultOffOmitsFollowupToolAndKeepsPromptV2() throws Exception {
        assertThat(followups.enabled()).isFalse();
        assertThat(followups.scanDue()).isZero();
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        UUID owner = UUID.randomUUID();
        UUID merchant = UUID.randomUUID();
        jdbc.sql("INSERT INTO principal(id,login,display_name) VALUES (:id,'u2-off','U2')").param("id", owner).update();
        jdbc.sql("INSERT INTO merchant(id,name) VALUES (:id,'U2 Off')").param("id", merchant).update();
        jdbc.sql("INSERT INTO merchant_member(merchant_id,principal_id,role_code) VALUES (:m,:p,'OWNER')")
                .param("m", merchant).param("p", owner).update();
        jdbc.sql("""
                INSERT INTO dev_credential(principal_id,password_hash,created_at,expires_at)
                VALUES (:p,:hash,clock_timestamp()-interval '1 day', clock_timestamp() + interval '1 day')
                """).param("p", owner).param("hash", encoder.encode(PASSWORD)).update();
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth("u2-off", PASSWORD);
        headers.setContentType(MediaType.APPLICATION_JSON);
        UUID groupId = id(post(rest, headers, "/merchants/" + merchant + "/groups", Map.of("name", "Off")));
        UUID campaign = id(post(rest, headers, "/merchants/" + merchant + "/campaigns", Map.of("name", "OffCamp")));
        UUID style = id(post(rest, headers, "/merchants/" + merchant + "/campaigns/" + campaign + "/styles",
                Map.of("name", "Bag", "category", "wear")));
        UUID asset = upload(rest, merchant);
        UUID revisionId = id(post(rest, headers, "/merchants/" + merchant + "/styles/" + style + "/revisions", Map.of(
                "assetIds", List.of(asset),
                "bomItems", List.of(Map.of("lineNo", 1, "materialCode", "FAB-1", "materialName", "Cotton",
                        "quantity", 1, "unit", "m", "costGap", true)),
                "notes", "v1")));
        UUID surveyId = id(post(rest, headers, "/merchants/" + merchant + "/groups/" + groupId + "/surveys",
                Map.of("revisionIds", List.of(revisionId))));
        post(rest, headers, "/merchants/" + merchant + "/groups/" + groupId + "/messages", Map.of(
                "clientMsgId", UUID.randomUUID(), "text", "还行吧", "card", Map.of("revisionId", revisionId)));
        evidence.set(jdbc.sql("""
                SELECT id FROM evidence_ref WHERE merchant_id = :m AND survey_id = :s ORDER BY seq LIMIT 1
                """).param("m", merchant).param("s", surveyId).query(UUID.class).single().toString());
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<JsonNode> created = rest.exchange(
                "/api/v1/merchants/" + merchant + "/surveys/" + surveyId + "/tickets", HttpMethod.POST,
                new HttpEntity<>(Map.of("revisionIds", List.of(revisionId), "objective", "default off"), headers),
                JsonNode.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        UUID runId = UUID.fromString(created.getBody().path("runId").asText());
        worker.claimAndRun(1);
        assertThat(jdbc.sql("SELECT status FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", runId).query(String.class).single()).isEqualTo("SUCCEEDED");
        assertThat(lastRequest.get()).doesNotContain("request_followup");
        assertThat(jdbc.sql("""
                SELECT instruction_version FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).single())
                .isEqualTo("research-agent-r3@2");
        assertThat(jdbc.sql("SELECT version FROM agent_spec WHERE id = 'research-agent-r3'")
                .query(String.class).single()).isEqualTo("2");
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
        body.add("file", new ByteArrayResource("u2".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return "u2.png";
            }
        });
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth("u2-off", PASSWORD);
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
}
