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
import java.util.LinkedHashMap;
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
import org.springframework.http.MediaType;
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

/**
 * S0-2: evidence cited by a research run must belong to one of the revisions its ticket studies
 * ({@code ticket_revision}), not just to the survey. The survey here covers V1 and V2, the ticket only V2 (the
 * version_mix situation), so V1 feedback must not support a V2 conclusion. Applies to the {@code evidence_verify}
 * tool and to the final-answer evidence check; the survey-level verify endpoint keeps the survey scope.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class EvidenceTicketScopeTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MINIO_USER = "test-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-ticket-scope";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final String OWNER = "ts-owner";
    private static final String AUTHOR = "ts-author";

    private static HttpServer openaiStub;
    private static HttpServer chatStub;
    /** Final answer the chat stub returns once the evidence_verify results are in the conversation. */
    private static final AtomicReference<String> finalAnswer = new AtomicReference<>();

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
            respond(exchange, "{\"data\":[{\"embedding\":" + vectorJson() + "}],\"usage\":{\"total_tokens\":8}}");
        });
        openaiStub.start();

        chatStub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        chatStub.createContext("/v1/chat/completions", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (!request.contains("\"role\":\"tool\"")) {
                respond(exchange, verifyCallsBody());
                return;
            }
            respond(exchange, finalBody(finalAnswer.get()));
        });
        chatStub.start();

        config.add("CRAFTPILOT_JDBC_URL", EvidenceTicketScopeTest::jdbcUrl);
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
    @Autowired RunWorker worker;

    static UUID merchant;
    static UUID surveyId;
    static UUID revisionV1;
    static UUID revisionV2;
    /** Feedback on V1 and on V2 of the same style, in the same survey. */
    static UUID evidenceV1;
    static UUID evidenceV2;

    @BeforeAll
    static void fixtures(@Autowired JdbcClient jdbc, @Autowired PasswordEncoder encoder,
                         @Autowired MinioClient minio, @Autowired TestRestTemplate rest) throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        merchant = UUID.randomUUID();
        jdbc.sql("INSERT INTO merchant(id,name) VALUES (:id,'Ticket Scope Merchant')").param("id", merchant).update();
        UUID owner = principal(jdbc, encoder, OWNER);
        jdbc.sql("INSERT INTO merchant_member(merchant_id,principal_id,role_code) VALUES (:m,:p,'OWNER')")
                .param("m", merchant).param("p", owner).update();

        UUID group = id(post(rest, OWNER, "/merchants/" + merchant + "/groups", Map.of("name", "TsRoom")));
        UUID campaign = id(post(rest, OWNER, "/merchants/" + merchant + "/campaigns", Map.of("name", "TsCamp")));
        UUID style = id(post(rest, OWNER, "/merchants/" + merchant + "/campaigns/" + campaign + "/styles",
                Map.of("name", "Tote", "category", "bag")));
        revisionV1 = revision(rest, style, null, "v1");
        revisionV2 = revision(rest, style, revisionV1, "v2");
        surveyId = id(post(rest, OWNER, "/merchants/" + merchant + "/groups/" + group + "/surveys",
                Map.of("revisionIds", List.of(revisionV1, revisionV2))));

        UUID author = principal(jdbc, encoder, AUTHOR);
        jdbc.sql("INSERT INTO merchant_member(merchant_id,principal_id,role_code) VALUES (:m,:p,'MEMBER')")
                .param("m", merchant).param("p", author).update();
        put(rest, OWNER, "/merchants/" + merchant + "/groups/" + group + "/members/" + author,
                Map.of("role", "ADMIN", "enabled", true));

        evidenceV1 = message(jdbc, rest, group, revisionV1, "V1 的面料太硬了");
        evidenceV2 = message(jdbc, rest, group, revisionV2, "V2 的面料软多了，会买");
        assertThat(revisionOf(jdbc, evidenceV1)).isEqualTo(revisionV1);
        assertThat(revisionOf(jdbc, evidenceV2)).isEqualTo(revisionV2);
    }

    @Test
    void finalAnswerCitingEvidenceOfARevisionOutsideTheTicketFails() {
        finalAnswer.set(answer(evidenceV1, evidenceV2));

        UUID run = runResearch(revisionV2);

        assertThat(status(run)).isEqualTo("FAILED");
        assertThat(terminalReason(run)).isEqualTo("EVIDENCE_VALIDATION_FAILED");
    }

    @Test
    void finalAnswerCitingOnlyTicketRevisionEvidenceSucceeds() {
        finalAnswer.set(answer(evidenceV2));

        UUID run = runResearch(revisionV2);

        assertThat(status(run)).isEqualTo("SUCCEEDED");
        assertThat(finalOutput(run).path("evidenceIds").get(0).asText()).isEqualTo(evidenceV2.toString());
    }

    @Test
    void evidenceVerifyToolOnlyAcceptsEvidenceOfTheTicketRevisions() {
        finalAnswer.set(answer(evidenceV2));

        UUID run = runResearch(revisionV2);

        assertThat(verifyToolResult(run, evidenceV1).path("valid").asBoolean()).isFalse();
        assertThat(verifyToolResult(run, evidenceV2).path("valid").asBoolean()).isTrue();
    }

    @Test
    void ticketCoveringBothRevisionsAcceptsEvidenceOfBoth() {
        finalAnswer.set(answer(evidenceV1, evidenceV2));

        UUID run = runResearch(revisionV1, revisionV2);

        assertThat(status(run)).isEqualTo("SUCCEEDED");
        assertThat(verifyToolResult(run, evidenceV1).path("valid").asBoolean()).isTrue();
    }

    @Test
    void surveyLevelVerifyEndpointKeepsTheSurveyScope() {
        JsonNode result = post(rest, OWNER, "/merchants/" + merchant + "/surveys/" + surveyId + "/evidence/verify",
                Map.of("evidenceIds", List.of(evidenceV1, evidenceV2)));

        assertThat(result.path("invalidIds")).isEmpty();
        assertThat(result.path("validIds")).hasSize(2);
    }

    // ---------------------------------------------------------------- helpers

    private static String answer(UUID... evidence) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("recommendation", "PRODUCE");
        out.put("summary", "test answer");
        out.put("evidenceIds", java.util.Arrays.stream(evidence).map(UUID::toString).toList());
        return JSON.writeValueAsString(out);
    }

    private UUID runResearch(UUID... revisions) {
        HttpHeaders headers = headers(OWNER);
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        var created = rest.exchange("/api/v1/merchants/" + merchant + "/surveys/" + surveyId + "/tickets",
                HttpMethod.POST, new HttpEntity<>(Map.of("revisionIds", List.of(revisions),
                        "objective", "Decide whether to produce"), headers), JsonNode.class);
        assertThat(created.getStatusCode().is2xxSuccessful()).as("create ticket -> %s", created.getBody()).isTrue();
        UUID run = UUID.fromString(created.getBody().path("runId").asText());
        for (int i = 0; i < 5 && List.of("QUEUED", "RUNNING", "RECOVERING").contains(status(run)); i++) {
            worker.claimAndRun(1);
        }
        return run;
    }

    private JsonNode verifyToolResult(UUID run, UUID evidenceId) {
        String body = jdbc.sql("""
                SELECT result_json::text FROM tool_invocation
                WHERE merchant_id = :m AND run_id = :run AND tool_name = 'evidence_verify'
                  AND arguments_json->>'evidenceId' = :e
                """).param("m", merchant).param("run", run).param("e", evidenceId.toString())
                .query(String.class).single();
        return JSON.readTree(body);
    }

    private String status(UUID run) {
        return jdbc.sql("SELECT status FROM agent_run WHERE merchant_id = :m AND id = :run")
                .param("m", merchant).param("run", run).query(String.class).single();
    }

    private String terminalReason(UUID run) {
        return jdbc.sql("SELECT coalesce(terminal_reason, '') FROM agent_run WHERE merchant_id = :m AND id = :run")
                .param("m", merchant).param("run", run).query(String.class).single();
    }

    private JsonNode finalOutput(UUID run) {
        return JSON.readTree(jdbc.sql("""
                SELECT final_output_json::text FROM agent_run WHERE merchant_id = :m AND id = :run
                """).param("m", merchant).param("run", run).query(String.class).single());
    }

    private static UUID revisionOf(JdbcClient jdbc, UUID evidenceId) {
        return jdbc.sql("SELECT revision_id FROM evidence_ref WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", evidenceId).query(UUID.class).single();
    }

    private static UUID message(JdbcClient jdbc, TestRestTemplate rest, UUID group, UUID revision, String text) {
        UUID messageId = id(post(rest, AUTHOR, "/merchants/" + merchant + "/groups/" + group + "/messages", Map.of(
                "clientMsgId", UUID.randomUUID(), "text", text, "card", Map.of("revisionId", revision))));
        return jdbc.sql("""
                SELECT e.id FROM evidence_ref e
                JOIN feedback_opinion o ON o.merchant_id = e.merchant_id AND o.id = e.source_id
                WHERE e.merchant_id = :m AND e.survey_id = :s AND e.source_type = 'FEEDBACK_OPINION'
                  AND o.message_id = :msg
                ORDER BY e.seq LIMIT 1
                """).param("m", merchant).param("s", surveyId).param("msg", messageId).query(UUID.class).single();
    }

    private static UUID principal(JdbcClient jdbc, PasswordEncoder encoder, String login) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO principal(id,login,display_name) VALUES (:id,:login,:login)")
                .param("id", id).param("login", login).update();
        jdbc.sql("""
                INSERT INTO dev_credential(principal_id,password_hash,created_at,expires_at)
                VALUES (:p,:h,clock_timestamp()-interval '1 day', clock_timestamp()+interval '1 day')
                """).param("p", id).param("h", encoder.encode(PASSWORD)).update();
        return id;
    }

    private static UUID revision(TestRestTemplate rest, UUID style, UUID parent, String notes) {
        UUID asset = uploadAsset(rest);
        Map<String, Object> body = new LinkedHashMap<>();
        if (parent != null) {
            body.put("parentRevisionId", parent);
        }
        body.put("assetIds", List.of(asset));
        body.put("bomItems", List.of(Map.of("lineNo", 1, "materialCode", "CTN-1", "materialName", "Cotton",
                "quantity", 1, "unit", "pc", "costGap", false)));
        body.put("notes", notes);
        return id(post(rest, OWNER, "/merchants/" + merchant + "/styles/" + style + "/revisions", body));
    }

    private static UUID id(JsonNode body) {
        return UUID.fromString(body.path("id").asText());
    }

    private static JsonNode post(TestRestTemplate rest, String login, String path, Object body) {
        var response = rest.exchange("/api/v1" + path, HttpMethod.POST, new HttpEntity<>(body, headers(login)),
                JsonNode.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).as("POST %s -> %s", path, response.getBody()).isTrue();
        return response.getBody();
    }

    private static void put(TestRestTemplate rest, String login, String path, Object body) {
        var response = rest.exchange("/api/v1" + path, HttpMethod.PUT, new HttpEntity<>(body, headers(login)),
                JsonNode.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).as("PUT %s -> %s", path, response.getBody()).isTrue();
    }

    private static HttpHeaders headers(String login) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth(login, PASSWORD);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static UUID uploadAsset(TestRestTemplate rest) {
        var body = new LinkedMultiValueMap<String, Object>();
        body.add("kind", "image");
        body.add("file", new ByteArrayResource(("ts-img-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return "ts.png";
            }
        });
        HttpHeaders headers = headers(OWNER);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        var resp = rest.exchange("/api/v1/merchants/" + merchant + "/assets", HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class);
        return UUID.fromString(resp.getBody().path("id").asText());
    }

    /** First turn: the model checks both pieces of evidence with the evidence_verify tool. */
    private static String verifyCallsBody() {
        List<Map<String, Object>> calls = List.of(
                Map.of("id", "call_v1", "type", "function", "function",
                        Map.of("name", "evidence_verify", "arguments", "{\"evidenceId\":\"" + evidenceV1 + "\"}")),
                Map.of("id", "call_v2", "type", "function", "function",
                        Map.of("name", "evidence_verify", "arguments", "{\"evidenceId\":\"" + evidenceV2 + "\"}")));
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", null);
        message.put("tool_calls", calls);
        return JSON.writeValueAsString(Map.of("id", "chatcmpl-verify",
                "choices", List.of(Map.of("finish_reason", "tool_calls", "message", message)),
                "usage", Map.of("prompt_tokens", 500, "completion_tokens", 50)));
    }

    private static String finalBody(String content) {
        return JSON.writeValueAsString(Map.of("id", "chatcmpl-final",
                "choices", List.of(Map.of("finish_reason", "stop",
                        "message", Map.of("role", "assistant", "content", content))),
                "usage", Map.of("prompt_tokens", 500, "completion_tokens", 80)));
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String vectorJson() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < 1536; i++) {
            sb.append(i == 0 ? "" : ",").append("0.5");
        }
        return sb.append(']').toString();
    }

    private static String jdbcUrl() {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=craftpilot_app,public";
    }
}
