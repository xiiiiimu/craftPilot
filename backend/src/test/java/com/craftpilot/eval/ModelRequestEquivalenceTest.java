package com.craftpilot.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.runtime.model.ChatModelGateway;
import com.craftpilot.runtime.tool.ToolBroker;
import com.craftpilot.runtime.workflow.AgentLoop;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * U4-0: capture the full outbound chat-completion JSON from Java {@link ChatModelGateway} and platform
 * {@code OpenAICompatibleChat} for C01-shaped scenarios (stub). Writes captures under
 * {@code target/eval/request-capture/} and {@code docs/evaluation/runs/u4/request-body-diff.md}.
 *
 * <p>Run: {@code mvnw test -Peval -Dtest=ModelRequestEquivalenceTest -Deval.captureModelRequests=true}
 */
@Tag("eval")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@Testcontainers
class ModelRequestEquivalenceTest {
    private static final String MINIO_USER = "reqcap-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-reqcap";
    private static final EvalStubServers STUBS = new EvalStubServers(0);
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();
    private static final Path CAPTURE_DIR = Path.of("target/eval/request-capture");
    private static final Path REPORT = Path.of("..", "docs/evaluation/runs/u4/request-body-diff.md")
            .toAbsolutePath().normalize();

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
        System.setProperty("eval.captureModelRequests", "true");
        STUBS.start();
        ModelRequestCapture.configure(CAPTURE_DIR);
        config.add("CRAFTPILOT_JDBC_URL", ModelRequestEquivalenceTest::jdbcUrl);
        config.add("CRAFTPILOT_POSTGRES_USER", POSTGRES::getUsername);
        config.add("CRAFTPILOT_POSTGRES_PASSWORD", POSTGRES::getPassword);
        config.add("CRAFTPILOT_REDIS_HOST", REDIS::getHost);
        config.add("CRAFTPILOT_REDIS_PORT", () -> REDIS.getMappedPort(6379).toString());
        config.add("CRAFTPILOT_MINIO_ENDPOINT", () -> "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000));
        config.add("CRAFTPILOT_MINIO_ACCESS_KEY", () -> MINIO_USER);
        config.add("CRAFTPILOT_MINIO_SECRET_KEY", () -> MINIO_PASSWORD);
        config.add("CRAFTPILOT_MINIO_BUCKET", () -> BUCKET);
        config.add("craftpilot.auth.dev-enabled", () -> "true");
        config.add("craftpilot.openai.base-url", STUBS::embeddingsBaseUrl);
        config.add("craftpilot.openai.api-key", () -> "stub");
        config.add("craftpilot.chat.base-url", STUBS::chatBaseUrl);
        config.add("craftpilot.chat.api-key", () -> "stub");
        config.add("craftpilot.chat.model", () -> "gpt-4o-mini");
        config.add("craftpilot.runtime.worker-enabled", () -> "false");
    }

    @AfterAll
    static void stopStubs() {
        STUBS.stop();
        ModelRequestCapture.clearThreadState();
    }

    @Autowired ChatModelGateway chat;
    @Autowired ToolBroker tools;
    @Autowired JdbcClient jdbc;
    @Autowired MinioClient minio;

    @Test
    void captureC01RequestBodiesAndWriteDiff() throws Exception {
        assertThat(ModelRequestCapture.enabled()).isTrue();
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        Files.createDirectories(CAPTURE_DIR);
        JsonNode root = MAPPER.readTree(new ClassPathResource("eval/request-body-scenarios.json").getInputStream());
        List<String> scenarioNames = new ArrayList<>();
        UUID merchant = UUID.randomUUID();
        jdbc.sql("INSERT INTO merchant(id,name) VALUES (:id,'req-cap')").param("id", merchant).update();
        UUID survey = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        List<Map<String, Object>> researchTools = tools.researchToolSchemas(merchant, survey, run);

        for (JsonNode spec : root.path("scenarios")) {
            String name = spec.path("name").asText();
            scenarioNames.add(name);
            List<Map<String, Object>> messages = loadMessages(spec);
            ModelRequestCapture.setScenario(name);
            ModelRequestCapture.setSide("java");
            inferForScenario(merchant, messages, researchTools, spec);
            ModelRequestCapture.clearThreadState();
        }

        runPlatformCapture();

        for (String name : scenarioNames) {
            assertThat(CAPTURE_DIR.resolve(name + "-java.json")).exists();
            assertThat(CAPTURE_DIR.resolve(name + "-platform.json")).exists();
        }
        new RequestBodyDiffWriter().write(CAPTURE_DIR, REPORT, scenarioNames);
        assertThat(REPORT).exists();
    }

    private void inferForScenario(UUID merchant, List<Map<String, Object>> messages,
                                  List<Map<String, Object>> researchTools, JsonNode spec) {
        String toolsKey = spec.path("tools").asText(null);
        List<Map<String, Object>> toolList = "empty".equals(toolsKey) ? List.of() : researchTools;
        String toolChoice = spec.path("tool_choice").asText("auto");
        int maxTokens = spec.path("max_tokens").asInt(AgentLoop.MAX_OUTPUT_TOKENS);
        Map<String, Object> responseFormat = null;
        if ("FINAL_FORMAT".equals(spec.path("response_format").asText(null))) {
            responseFormat = AgentLoop.FINAL_FORMAT;
        }
        chat.infer(merchant, messages, toolList, maxTokens, responseFormat, toolChoice);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> loadMessages(JsonNode spec) throws IOException {
        if (!spec.path("messages").isNull() && spec.path("messages").isArray()) {
            return MAPPER.convertValue(spec.path("messages"), List.class);
        }
        String file = spec.path("messagesFile").asText(null);
        if (file == null || file.isBlank()) {
            throw new IllegalStateException("scenario needs messages or messagesFile: " + spec.path("name"));
        }
        try (var in = new ClassPathResource("eval/" + file).getInputStream()) {
            return MAPPER.readValue(in, List.class);
        }
    }

    private static void runPlatformCapture() throws IOException, InterruptedException {
        Path script = Path.of("..", "scripts/eval/capture_platform_gateway.py").toAbsolutePath().normalize();
        Path platformDir = Path.of("..", "agent-platform").toAbsolutePath().normalize();
        String python = python(platformDir);
        ProcessBuilder builder = new ProcessBuilder(
                List.of(python, script.toString(), STUBS.chatBaseUrl(), CAPTURE_DIR.toAbsolutePath().toString()));
        builder.directory(Path.of(".").toAbsolutePath().toFile());
        builder.redirectErrorStream(true);
        builder.environment().put("CRAFTPILOT_CHAT_MODEL", "gpt-4o-mini");
        Process process = builder.start();
        String log = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new IllegalStateException("platform capture failed: " + log);
        }
    }

    private static String python(Path platformDir) {
        Path venv = platformDir.resolve(".venv/Scripts/python.exe");
        if (Files.isRegularFile(venv)) {
            return venv.toString();
        }
        venv = platformDir.resolve(".venv/bin/python");
        if (Files.isRegularFile(venv)) {
            return venv.toString();
        }
        return "python";
    }

    private static String jdbcUrl() {
        return "jdbc:postgresql://%s:%d/%s".formatted(
                POSTGRES.getHost(), POSTGRES.getMappedPort(5432), POSTGRES.getDatabaseName());
    }
}