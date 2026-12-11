package com.craftpilot.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.runtime.worker.RunWorker;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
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

/** U2-3 live smoke: three hold_sparse cases, once each, cost cap $0.05. */
@Tag("eval")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class U2FollowupSmokeTest {
    private static final String MINIO_USER = "smoke-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-u2-smoke";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final BigDecimal CAP = new BigDecimal("0.05");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> DOTENV = loadDotEnv();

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
        config.add("CRAFTPILOT_JDBC_URL", U2FollowupSmokeTest::jdbcUrl);
        config.add("CRAFTPILOT_POSTGRES_USER", POSTGRES::getUsername);
        config.add("CRAFTPILOT_POSTGRES_PASSWORD", POSTGRES::getPassword);
        config.add("CRAFTPILOT_REDIS_HOST", REDIS::getHost);
        config.add("CRAFTPILOT_REDIS_PORT", () -> REDIS.getMappedPort(6379).toString());
        config.add("CRAFTPILOT_MINIO_ENDPOINT", () -> "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000));
        config.add("CRAFTPILOT_MINIO_ACCESS_KEY", () -> MINIO_USER);
        config.add("CRAFTPILOT_MINIO_SECRET_KEY", () -> MINIO_PASSWORD);
        config.add("CRAFTPILOT_MINIO_BUCKET", () -> BUCKET);
        config.add("craftpilot.auth.dev-enabled", () -> "true");
        config.add("craftpilot.outbox.dispatch-enabled", () -> "false");
        config.add("craftpilot.runtime.worker-enabled", () -> "false");
        config.add("craftpilot.runtime.followup-enabled", () -> "true");
        config.add("craftpilot.runtime.research-prompt-version", () -> "5");
        config.add("craftpilot.runtime.followup-scan-interval-ms", () -> "3600000");
        String openaiKey = required("CRAFTPILOT_OPENAI_API_KEY");
        String chatKey = first(DOTENV.get("CRAFTPILOT_CHAT_API_KEY"), openaiKey);
        String openaiBase = first(DOTENV.get("CRAFTPILOT_OPENAI_BASE_URL"), "https://api.openai.com");
        String chatBase = first(DOTENV.get("CRAFTPILOT_CHAT_BASE_URL"), openaiBase);
        String chatModel = first(DOTENV.get("CRAFTPILOT_CHAT_MODEL"), "gpt-4o-mini");
        config.add("craftpilot.openai.base-url", () -> openaiBase);
        config.add("craftpilot.openai.api-key", () -> openaiKey);
        config.add("craftpilot.chat.base-url", () -> chatBase);
        config.add("craftpilot.chat.api-key", () -> chatKey);
        config.add("craftpilot.chat.model", () -> chatModel);
        String embeddingModel = DOTENV.get("CRAFTPILOT_OPENAI_EMBEDDING_MODEL");
        if (embeddingModel != null && !embeddingModel.isBlank()) {
            config.add("craftpilot.openai.embedding-model", () -> embeddingModel);
        }
    }

    @Autowired TestRestTemplate rest;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired RunWorker worker;
    @Autowired MinioClient minio;

    @Test
    void threeHoldSparseCasesCompleteWithinCostCap() throws Exception {
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        UUID owner = UUID.randomUUID();
        UUID merchant = UUID.randomUUID();
        UUID member = UUID.randomUUID();
        jdbc.sql("INSERT INTO principal(id,login,display_name) VALUES (:id,'u2-smoke','Smoke')")
                .param("id", owner).update();
        jdbc.sql("INSERT INTO principal(id,login,display_name) VALUES (:id,'u2-smoke-member','Member')")
                .param("id", member).update();
        jdbc.sql("INSERT INTO merchant(id,name) VALUES (:id,'U2 Smoke')").param("id", merchant).update();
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

        JsonNode cases = JSON.readTree(getClass().getResourceAsStream("/eval/research-cases-v3.json"))
                .path("cases");
        List<Map<String, Object>> rows = new ArrayList<>();
        BigDecimal spent = BigDecimal.ZERO;
        for (String caseId : List.of("C16", "C17", "C18")) {
            if (spent.compareTo(CAP) >= 0) {
                rows.add(Map.of("caseId", caseId, "status", "SKIPPED_BUDGET", "costUsd", spent));
                break;
            }
            JsonNode sample = null;
            for (JsonNode item : cases) {
                if (caseId.equals(item.path("id").asText())) {
                    sample = item;
                    break;
                }
            }
            assertThat(sample).isNotNull();
            Map<String, Object> row = runCase(merchant, owner, member, sample);
            BigDecimal cost = (BigDecimal) row.get("costUsd");
            spent = spent.add(cost == null ? BigDecimal.ZERO : cost);
            row.put("spentUsd", spent);
            rows.add(row);
            if (spent.compareTo(CAP) > 0) {
                break;
            }
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("cases", rows);
        report.put("spentUsd", spent);
        report.put("capUsd", CAP);
        Path out = Path.of("target", "u2-smoke.json");
        Files.createDirectories(out.getParent());
        Files.writeString(out, JSON.writeValueAsString(report));
        assertThat(spent).isLessThanOrEqualTo(CAP);
        assertThat(rows).hasSize(3);
        for (Map<String, Object> row : rows) {
            assertThat(row.get("status")).isIn("SUCCEEDED", "FAILED", "EXPIRED");
            assertThat(row.get("stuck")).isEqualTo(false);
        }
    }

    private Map<String, Object> runCase(UUID merchant, UUID owner, UUID member, JsonNode sample) {
        String caseId = sample.path("id").asText();
        HttpHeaders headers = headers("u2-smoke");
        UUID groupId = id(post(headers, "/merchants/" + merchant + "/groups", Map.of("name", caseId)));
        rest.exchange("/api/v1/merchants/" + merchant + "/groups/" + groupId + "/members/" + member, HttpMethod.PUT,
                new HttpEntity<>(Map.of("role", "MEMBER", "enabled", true), headers), JsonNode.class);
        UUID campaign = id(post(headers, "/merchants/" + merchant + "/campaigns", Map.of("name", caseId + "-camp")));
        UUID style = id(post(headers, "/merchants/" + merchant + "/campaigns/" + campaign + "/styles",
                Map.of("name", sample.path("style").path("name").asText(),
                        "category", sample.path("style").path("category").asText())));
        UUID asset = upload(merchant);
        JsonNode revision = sample.path("revisions").get(0);
        UUID revisionId = id(post(headers, "/merchants/" + merchant + "/styles/" + style + "/revisions", Map.of(
                "assetIds", List.of(asset),
                "bomItems", List.of(Map.of("lineNo", 1,
                        "materialCode", revision.path("materialCode").asText(),
                        "materialName", revision.path("materialName").asText(),
                        "quantity", 1, "unit", "m", "costGap", true)),
                "notes", revision.path("notes").asText())));
        UUID surveyId = id(post(headers, "/merchants/" + merchant + "/groups/" + groupId + "/surveys",
                Map.of("revisionIds", List.of(revisionId))));
        for (JsonNode message : sample.path("messages")) {
            post(headers, "/merchants/" + merchant + "/groups/" + groupId + "/messages", Map.of(
                    "clientMsgId", UUID.randomUUID(),
                    "text", message.path("text").asText(),
                    "card", Map.of("revisionId", revisionId)));
        }
        int voter = 0;
        for (JsonNode poll : sample.path("polls")) {
            UUID pollId = id(post(headers, "/merchants/" + merchant + "/surveys/" + surveyId + "/polls", Map.of(
                    "revisionId", revisionId,
                    "kind", poll.path("kind").asText(),
                    "question", poll.path("question").asText(),
                    "options", labels(poll))));
            for (JsonNode option : poll.path("options")) {
                UUID optionId = jdbc.sql("""
                        SELECT id FROM survey_poll_option
                        WHERE merchant_id = :m AND poll_id = :p AND label = :label
                        """).param("m", merchant).param("p", pollId).param("label", option.path("label").asText())
                        .query(UUID.class).single();
                for (int i = 0; i < option.path("votes").asInt(); i++) {
                    UUID voterId = voter++ == 0 ? owner : member;
                    HttpHeaders voteHeaders = voterId.equals(owner) ? headers : headers("u2-smoke-member");
                    rest.exchange("/api/v1/merchants/" + merchant + "/surveys/" + surveyId + "/polls/" + pollId + "/vote",
                            HttpMethod.PUT, new HttpEntity<>(Map.of("optionId", optionId), voteHeaders), JsonNode.class);
                }
            }
        }
        HttpHeaders ticketHeaders = headers("u2-smoke");
        ticketHeaders.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<JsonNode> created = rest.exchange(
                "/api/v1/merchants/" + merchant + "/surveys/" + surveyId + "/tickets", HttpMethod.POST,
                new HttpEntity<>(Map.of("revisionIds", List.of(revisionId),
                        "objective", sample.path("objective").asText()), ticketHeaders), JsonNode.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        UUID runId = UUID.fromString(created.getBody().path("runId").asText());
        boolean asked = false;
        boolean approved = false;
        boolean published = false;
        boolean feedbackSent = false;
        boolean resumed = false;
        for (int i = 0; i < 80; i++) {
            String status = status(merchant, runId);
            if (List.of("SUCCEEDED", "FAILED", "CANCELLED", "EXPIRED").contains(status)) {
                break;
            }
            if ("WAITING_APPROVAL".equals(status)) {
                asked = true;
                UUID approvalId = jdbc.sql("""
                        SELECT id FROM approval WHERE merchant_id = :m AND run_id = :r AND status = 'PENDING'
                        ORDER BY created_at DESC LIMIT 1
                        """).param("m", merchant).param("r", runId).query(UUID.class).single();
                ResponseEntity<JsonNode> decided = rest.exchange(
                        "/api/v1/merchants/" + merchant + "/runtime/approvals/" + approvalId + "/decide",
                        HttpMethod.POST, new HttpEntity<>(Map.of("approve", true, "reason", "smoke",
                                "expectedVersion", 0), headers), JsonNode.class);
                assertThat(decided.getStatusCode().is2xxSuccessful()).as("%s", decided.getBody()).isTrue();
                approved = true;
                continue;
            }
            if ("WAITING_FOLLOWUP".equals(status)) {
                published = true;
                if (!feedbackSent) {
                    UUID messageId = jdbc.sql("""
                            SELECT message_id FROM followup_request WHERE merchant_id = :m AND run_id = :r
                            """).param("m", merchant).param("r", runId).query(UUID.class).optional().orElse(null);
                    UUID pollId = jdbc.sql("""
                            SELECT poll_id FROM followup_request WHERE merchant_id = :m AND run_id = :r
                            """).param("m", merchant).param("r", runId).query(UUID.class).optional().orElse(null);
                    if (messageId != null) {
                        post(headers("u2-smoke-member"),
                                "/merchants/" + merchant + "/groups/" + groupId + "/messages", Map.of(
                                        "clientMsgId", UUID.randomUUID(),
                                        "text", "喜欢面料，做工不错",
                                        "replyToId", messageId));
                        feedbackSent = true;
                    } else if (pollId != null) {
                        UUID optionId = jdbc.sql("""
                                SELECT id FROM survey_poll_option WHERE merchant_id = :m AND poll_id = :p
                                ORDER BY position LIMIT 1
                                """).param("m", merchant).param("p", pollId).query(UUID.class).single();
                        ResponseEntity<JsonNode> voted = rest.exchange(
                                "/api/v1/merchants/" + merchant + "/surveys/" + surveyId + "/polls/" + pollId + "/vote",
                                HttpMethod.PUT, new HttpEntity<>(Map.of("optionId", optionId),
                                        headers("u2-smoke-member")), JsonNode.class);
                        assertThat(voted.getStatusCode().is2xxSuccessful()).as("%s", voted.getBody()).isTrue();
                        feedbackSent = true;
                    }
                }
                continue;
            }
            if (asked && feedbackSent && List.of("QUEUED", "RUNNING", "SUCCEEDED", "FAILED", "EXPIRED")
                    .contains(status)) {
                resumed = true;
            }
            if (worker.claimAndRun(1) == 0 && "QUEUED".equals(status(merchant, runId))) {
                break;
            }
        }
        String finalStatus = status(merchant, runId);
        if (asked && feedbackSent && !List.of("WAITING_APPROVAL", "WAITING_FOLLOWUP").contains(finalStatus)) {
            resumed = resumed || jdbc.sql("""
                    SELECT COUNT(*) FROM resume_command WHERE merchant_id = :m AND run_id = :r
                    """).param("m", merchant).param("r", runId).query(Long.class).single() > 0;
        }
        boolean stuck = List.of("WAITING_APPROVAL", "WAITING_FOLLOWUP", "QUEUED", "RUNNING").contains(finalStatus);
        BigDecimal cost = jdbc.sql("SELECT cost_used_usd FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", runId).query(BigDecimal.class).single();
        BigDecimal ledger = jdbc.sql("""
                SELECT COALESCE(SUM(cost_usd), 0) FROM usage_ledger WHERE merchant_id = :m AND run_id = :r
                """).param("m", merchant).param("r", runId).query(BigDecimal.class).single();
        if (ledger != null && ledger.compareTo(cost) > 0) {
            cost = ledger;
        }
        String question = jdbc.sql("""
                SELECT question FROM followup_request WHERE merchant_id = :m AND run_id = :r
                ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).optional().orElse("");
        String instructionVersion = jdbc.sql("""
                SELECT instruction_version FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).optional().orElse("");
        String firstTools = jdbc.sql("""
                SELECT tool_schemas_json::text FROM context_snapshot
                WHERE merchant_id = :m AND run_id = :r ORDER BY created_at LIMIT 1
                """).param("m", merchant).param("r", runId).query(String.class).optional().orElse("");
        boolean publishedNow = published || jdbc.sql("""
                SELECT COUNT(*) FROM followup_request
                WHERE merchant_id = :m AND run_id = :r AND published_at IS NOT NULL
                """).param("m", merchant).param("r", runId).query(Long.class).single() > 0;
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("caseId", caseId);
        row.put("runId", runId.toString());
        row.put("status", finalStatus);
        row.put("terminalReason", jdbc.sql("""
                SELECT COALESCE(terminal_reason, '') FROM agent_run WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", runId).query(String.class).single());
        row.put("asked", asked);
        row.put("question", question);
        row.put("approved", approved);
        row.put("published", publishedNow);
        row.put("feedbackSent", feedbackSent);
        row.put("resumed", resumed);
        row.put("flowCompleted", asked && approved && publishedNow && feedbackSent && resumed
                && List.of("SUCCEEDED", "FAILED", "EXPIRED").contains(finalStatus));
        row.put("instructionVersion", instructionVersion);
        row.put("followupToolOffered", firstTools.contains("request_followup"));
        row.put("stuck", stuck);
        row.put("costUsd", cost);
        row.put("recommendation", jdbc.sql("""
                SELECT COALESCE(final_output_json ->> 'recommendation', '') FROM agent_run
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", runId).query(String.class).single());
        return row;
    }

    private static List<String> labels(JsonNode poll) {
        List<String> labels = new ArrayList<>();
        for (JsonNode option : poll.path("options")) {
            labels.add(option.path("label").asText());
        }
        return labels;
    }

    private String status(UUID merchant, UUID runId) {
        return jdbc.sql("SELECT status FROM agent_run WHERE merchant_id = :m AND id = :id")
                .param("m", merchant).param("id", runId).query(String.class).single();
    }

    private JsonNode post(HttpHeaders headers, String path, Object body) {
        ResponseEntity<JsonNode> response = rest.exchange("/api/v1" + path, HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).as(path + " " + response.getStatusCode()
                + " " + response.getBody()).isTrue();
        return response.getBody();
    }

    private UUID upload(UUID merchant) {
        var body = new LinkedMultiValueMap<String, Object>();
        body.add("kind", "image");
        body.add("file", new ByteArrayResource("smoke".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return "smoke.png";
            }
        });
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth("u2-smoke", PASSWORD);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        ResponseEntity<JsonNode> response = rest.exchange("/api/v1/merchants/" + merchant + "/assets", HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(response.getBody().path("id").asText());
    }

    private static HttpHeaders headers(String login) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth(login, PASSWORD);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static UUID id(JsonNode body) {
        return UUID.fromString(body.path("id").asText());
    }

    private static String jdbcUrl() {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=craftpilot_app,public";
    }

    private static String required(String name) {
        String value = first(System.getenv(name), DOTENV.get(name));
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("U2 smoke needs " + name + " in the environment or .env");
        }
        return value;
    }

    private static String first(String left, String right) {
        return left == null || left.isBlank() ? right : left;
    }

    private static Map<String, String> loadDotEnv() {
        Map<String, String> values = new LinkedHashMap<>();
        Path file = Path.of("..").toAbsolutePath().normalize().resolve(".env");
        if (!Files.isRegularFile(file)) {
            file = Path.of(".env").toAbsolutePath().normalize();
        }
        if (!Files.isRegularFile(file)) {
            return values;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || !trimmed.contains("=")) {
                    continue;
                }
                int split = trimmed.indexOf('=');
                String key = trimmed.substring(0, split).trim();
                String value = trimmed.substring(split + 1).trim();
                if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
                    value = value.substring(1, value.length() - 1);
                }
                values.put(key, value);
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to read local environment file");
        }
        return values;
    }
}
