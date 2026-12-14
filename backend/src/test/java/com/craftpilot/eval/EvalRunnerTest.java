package com.craftpilot.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;

import com.craftpilot.retrieval.RetrievalService;
import com.craftpilot.runtime.external.InternalServer;
import com.craftpilot.runtime.mcp.McpClient;
import com.craftpilot.runtime.model.ChatModelGateway;
import com.craftpilot.runtime.model.ChatPricing;
import com.craftpilot.runtime.release.AgentSpecResolver;
import com.craftpilot.runtime.tool.ToolBroker;
import com.craftpilot.runtime.release.RuntimeVersions;
import com.craftpilot.runtime.worker.RunWorker;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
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
 * End-to-end evaluation runner (plan.md "评测工具与实现"). For every research and adversarial case it builds the
 * merchant, style, revisions, survey, chat feedback and polls through the business API, triggers a research ticket,
 * drives the worker to a terminal state and writes one row per run to {@code eval-runs.csv} (plus per-turn rows to
 * {@code eval-turns.csv} and run metadata to {@code eval-meta.json}). {@code scripts/eval/eval_report.py} turns the
 * output directory into a Markdown report.
 *
 * <p>Offline only for now: the chat model is {@link EvalStubServers}' deterministic stub, so quality columns
 * exercise the pipeline but say nothing about model quality. Not part of the default build ({@code @Tag("eval")});
 * run with {@code mvnw test -Peval}. System properties: {@code eval.outDir} (default {@code target/eval/latest}),
 * {@code eval.repeats} (default 1), {@code eval.researchTokenBudget} (default 24000),
 * {@code eval.stubLatencyMs} (default 50), {@code eval.cases} (comma-separated case ids, default all),
 * {@code eval.mode} ({@code stub} default, or {@code live}), {@code eval.maxCostUsd} (default 0.50) and
 * {@code eval.dataset} (default {@code v1}; selects {@code eval/*-<version>.json}).
 *
 * <p>{@code eval.path} picks the agent loop: {@code java} (default, {@code AgentLoop} driven by {@code RunWorker} in
 * this JVM), {@code lg} (tickets use {@code launch-research-lg} and {@link LgWorkerProcess}), {@code platform}
 * ({@code agent-platform} workflow and {@link AgentPlatformProcess}), or {@code compare} (each case×repeat runs
 * java then platform interleaved under one cost cap). Each row includes a {@code path} column ({@code java|platform|lg});
 * {@code eval-meta.json} records the configured path under {@code settings.path}.
 *
 * <p>Live mode calls the real chat and embedding providers configured by {@code CRAFTPILOT_CHAT_*} /
 * {@code CRAFTPILOT_OPENAI_*} (environment or {@code .env}); MCP stays on the local stub server. It refuses to start
 * without keys or a positive cap, refuses plans whose worst-case cost exceeds the cap, and stops starting runs once
 * spent + one more run's ceiling would cross it, marking the rest {@code SKIPPED_BUDGET}.
 */
@Tag("eval")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("dev")
@Testcontainers
class EvalRunnerTest {
    static final EvalSettings SETTINGS = EvalSettings.fromEnvironment();
    static final int RESEARCH_TOKEN_BUDGET = SETTINGS.researchTokenBudget();
    static final int REPEATS = SETTINGS.repeats();
    static final long STUB_LATENCY_MS = SETTINGS.stubLatencyMs();
    static final String CHAT_MODEL = SETTINGS.chatModel();
    /** Research runs are capped at agent_spec.max_turns (8) and AgentLoop.MAX_OUTPUT_TOKENS (800) per turn. */
    static final int RESEARCH_MAX_TURNS = 8;
    static final int RESEARCH_MAX_OUTPUT_TOKENS = 800;
    static final String SKIPPED_BUDGET = "SKIPPED_BUDGET";
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "CANCELLED");
    private static final String MINIO_USER = "eval-" + UUID.randomUUID();
    private static final String MINIO_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET = "craftpilot-eval";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final String WORKER_SECRET = secret();
    private static final String RUN_TOKEN_KEY = secret();
    static final String LG_WORKFLOW = "launch-research-lg";
    static final String PLATFORM_WORKFLOW = "agent-platform";
    private static final int AGENT_PLATFORM_PORT = reservePort();
    static final String PLATFORM_API_SECRET = secret();
    /** {@code -Deval.smokeChecks=true}: publish / ledger / SSE checks after succeeded research runs. */
    static final boolean SMOKE_CHECKS = Boolean.parseBoolean(System.getProperty("eval.smokeChecks", "false"));
    /** eval.path=lg: how long one run may take before the evaluation gives up on the worker. */
    static final long LG_RUN_TIMEOUT_MS = Long.parseLong(System.getProperty("eval.lgRunTimeoutSeconds", "300")) * 1000;
    /**
     * Fault injection for eval.path=lg (S3 criterion 6): {@code model} hard-kills the worker while a model call of
     * the run is in flight (use a stub latency of a second or more), {@code tools} right after the run's first turn
     * is committed, i.e. before or while its tools run. A second worker process must then recover the run (lease
     * shortened to {@link #KILL_LEASE_SECONDS}); every run row gets the recovery and ledger reconciliation columns.
     */
    static final String LG_KILL = System.getProperty("eval.lgKill", "").trim().toLowerCase();
    static final int KILL_LEASE_SECONDS = 6;
    /** S5 item 7, {@code -Deval.fault=search-first}: the first evidence_search of every run fails. */
    static final EvalFault FAULT = EvalFault.fromProperty(System.getProperty("eval.fault", ""));
    /** run id -> what fault injection did and what the ledger says afterwards. */
    private final Map<UUID, Map<String, Object>> killRecords = new LinkedHashMap<>();
    private int workerGeneration = 1;

    private static final EvalStubServers STUBS = new EvalStubServers(STUB_LATENCY_MS);
    static JdbcClient agentJdbc;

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
        STUBS.start();
        config.add("CRAFTPILOT_JDBC_URL", EvalRunnerTest::jdbcUrl);
        config.add("CRAFTPILOT_POSTGRES_USER", POSTGRES::getUsername);
        config.add("CRAFTPILOT_POSTGRES_PASSWORD", POSTGRES::getPassword);
        config.add("CRAFTPILOT_REDIS_HOST", REDIS::getHost);
        config.add("CRAFTPILOT_REDIS_PORT", () -> REDIS.getMappedPort(6379).toString());
        config.add("CRAFTPILOT_MINIO_ENDPOINT", () -> "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000));
        config.add("CRAFTPILOT_MINIO_ACCESS_KEY", () -> MINIO_USER);
        config.add("CRAFTPILOT_MINIO_SECRET_KEY", () -> MINIO_PASSWORD);
        config.add("CRAFTPILOT_MINIO_BUCKET", () -> BUCKET);
        config.add("craftpilot.auth.dev-enabled", () -> "true");
        if (SETTINGS.live()) {
            config.add("craftpilot.openai.base-url", SETTINGS::embeddingsBaseUrl);
            config.add("craftpilot.openai.api-key", SETTINGS::embeddingsKey);
            config.add("craftpilot.chat.base-url", SETTINGS::chatBaseUrl);
            config.add("craftpilot.chat.api-key", SETTINGS::chatKey);
        } else {
            config.add("craftpilot.openai.base-url", STUBS::embeddingsBaseUrl);
            config.add("craftpilot.openai.api-key", () -> "stub");
            config.add("craftpilot.chat.base-url", STUBS::chatBaseUrl);
            config.add("craftpilot.chat.api-key", () -> "stub");
        }
        config.add("craftpilot.chat.model", () -> CHAT_MODEL);
        config.add("craftpilot.runtime.research-token-budget", () -> String.valueOf(RESEARCH_TOKEN_BUDGET));
        // Version pins for controlled experiments; empty = latest prompt / released tool output.
        config.add("craftpilot.runtime.research-prompt-version", () -> System.getProperty("eval.promptVersion", ""));
        config.add("craftpilot.runtime.tool-versions.survey-get-stats",
                () -> System.getProperty("eval.surveyStatsVersion", ""));
        config.add("craftpilot.runtime.final-consistency-check", EvalRunnerTest::finalConsistencyCheck);
        // S4: Java-loop context layout and turn awareness (the LangGraph worker builds its own context)
        if (SETTINGS.lg() && (!contextMode().equals("legacy") || Boolean.parseBoolean(turnAwareness()))) {
            throw new IllegalStateException("eval.contextMode / eval.turnAwareness apply to eval.path=java only");
        }
        config.add("craftpilot.runtime.context-mode", EvalRunnerTest::contextMode);
        config.add("craftpilot.runtime.turn-awareness", EvalRunnerTest::turnAwareness);
        // U0 switches stay off unless the evaluation asks for them. Production defaults stay off.
        config.add("craftpilot.runtime.final-parse-repair", () -> u0Switch("eval.finalParseRepair"));
        config.add("craftpilot.runtime.parallel-readonly-tools", () -> u0Switch("eval.parallelReadonlyTools"));
        config.add("craftpilot.runtime.research-memory", () -> u0Switch("eval.researchMemory"));
        config.add("craftpilot.runtime.publish-research-report", () -> u0Switch("eval.publishResearchReport"));
        config.add("craftpilot.runtime.run-event-stream", () -> u0Switch("eval.runEventStream"));
        config.add("craftpilot.outbox.dispatch-enabled", () -> SETTINGS.needsPlatform() ? "true" : "false");
        config.add("craftpilot.runtime.worker-enabled", () -> "false");
        if (!LG_KILL.isEmpty() && (!SETTINGS.lg() || !Set.of("model", "tools").contains(LG_KILL))) {
            throw new IllegalStateException("eval.lgKill must be 'model' or 'tools' and needs eval.path=lg");
        }
        if (!LG_KILL.isEmpty()) {
            config.add("craftpilot.runtime.lease-seconds", () -> String.valueOf(KILL_LEASE_SECONDS));
        }
        if (SETTINGS.needsInternal()) {
            config.add("craftpilot.internal.enabled", () -> "true");
            config.add("craftpilot.internal.port", () -> "0");
            config.add("craftpilot.internal.worker-secret", () -> WORKER_SECRET);
            config.add("craftpilot.internal.run-token-key", () -> RUN_TOKEN_KEY);
        }
        if (SETTINGS.needsPlatform()) {
            ensureAgentDatabase();
            agentJdbc = JdbcClient.create(new DriverManagerDataSource(agentJdbcUrl()));
            config.add("craftpilot.agent-platform.enabled", () -> "true");
            config.add("craftpilot.agent-platform.secret", () -> PLATFORM_API_SECRET);
            config.add("craftpilot.agent-platform.base-url", () -> "http://127.0.0.1:" + AGENT_PLATFORM_PORT);
            // U4-6: exercise the production default (omit workflowId on platform tickets).
            config.add("craftpilot.runtime.default-research-workflow", () -> PLATFORM_WORKFLOW);
        } else {
            config.add("craftpilot.runtime.default-research-workflow", () -> "launch-research-r3");
        }
    }

    private static int reservePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    private static void ensureAgentDatabase() {
        try (Connection connection = POSTGRES.createConnection("")) {
            connection.createStatement().execute("CREATE DATABASE craftpilot_agent");
        } catch (SQLException ex) {
            if ("42P04".equals(ex.getSQLState())) {
                return;
            }
            throw new IllegalStateException("cannot create craftpilot_agent database", ex);
        }
    }

    static String agentAsyncpgUrl() {
        return "postgresql://%s:%s@%s:%d/craftpilot_agent".formatted(
                urlEncode(POSTGRES.getUsername()), urlEncode(POSTGRES.getPassword()),
                POSTGRES.getHost(), POSTGRES.getMappedPort(5432));
    }

    private static String agentJdbcUrl() {
        return "jdbc:postgresql://%s:%d/craftpilot_agent".formatted(
                POSTGRES.getHost(), POSTGRES.getMappedPort(5432))
                + "?user=" + urlEncode(POSTGRES.getUsername())
                + "&password=" + urlEncode(POSTGRES.getPassword());
    }

    private static String urlEncode(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String secret() {
        return UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
    }

    @AfterAll
    static void stopStubs() {
        STUBS.stop();
    }

    @Autowired TestRestTemplate rest;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired RunWorker worker;
    @Autowired McpClient mcp;
    @Autowired MinioClient minio;
    @Autowired ObjectMapper mapper;
    @Autowired ChatPricing pricing;
    @Autowired AgentSpecResolver specs;
    @Autowired ToolBroker toolBroker;
    @Autowired RuntimeVersions versions;
    @Autowired InternalServer internal;
    @MockitoSpyBean RetrievalService retrieval;
    @Autowired org.springframework.core.env.Environment environment;
    @Autowired com.craftpilot.model.EmbeddingClient embeddings;
    @Autowired javax.sql.DataSource dataSource;
    private LgWorkerProcess lgWorker;
    private AgentPlatformProcess platformProcess;
    private final List<Map<String, Object>> multiReadonlyTurns = new ArrayList<>();
    private final List<Map<String, Object>> memoryChecks = new ArrayList<>();
    /** Spy only to record each response's raw text by model call id; every call still goes to the real gateway. */
    @MockitoSpyBean ChatModelGateway chat;
    /** model_call_attempt.id -> raw response content (the database keeps only 900 characters of it). */
    private static final Map<UUID, String> RAW_OUTPUTS = new ConcurrentHashMap<>();

    @Test
    void runEvaluation() throws Exception {
        Instant started = Instant.now();
        Path outDir = EvalOutput.outDir();
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
        if (SETTINGS.suite().equals("retrieval")) {
            retrievalEvaluation(started, outDir);
            return;
        }
        if (SETTINGS.suite().equals("retrieval-ablation")) {
            retrievalAblation(started, outDir);
            return;
        }
        if (SETTINGS.suite().equals("load")) {
            loadEvaluation(started, outDir);
            return;
        }
        String dataset = EvalOutput.datasetVersion();
        List<JsonNode> researchCases = selected(EvalOutput.datasetItems(mapper, "research-cases", "cases"));
        List<JsonNode> adversarialCases = selected(EvalOutput.datasetItems(mapper, "adversarial-cases", "cases"));
        int plannedRuns = 0;
        for (JsonNode c : researchCases) {
            plannedRuns += SETTINGS.repeatsFor(c.path("id").asText());
        }
        for (JsonNode c : adversarialCases) {
            plannedRuns += SETTINGS.repeatsFor(c.path("id").asText());
        }
        if (SETTINGS.compare()) {
            plannedRuns *= 2;
        }
        assertThat(plannedRuns).as("eval.cases matched no case ids").isPositive();
        EvalBudget budget = new EvalBudget(SETTINGS.maxCostUsd(), EvalBudget.perRunCeiling(
                pricing, CHAT_MODEL, RESEARCH_TOKEN_BUDGET, RESEARCH_MAX_TURNS, RESEARCH_MAX_OUTPUT_TOKENS));
        if (SETTINGS.live()) {
            budget.preflight(plannedRuns);
        }
        System.out.printf("eval: %s, %d runs planned, worst case $%s, cap $%s%n", SETTINGS.describe(), plannedRuns,
                budget.worstCase(plannedRuns).toPlainString(), budget.cap().toPlainString());

        EvalOutput.recordRawOutputs(chat, RAW_OUTPUTS, InvocationOnMock::callRealMethod);
        if (FAULT.enabled()) {
            doAnswer(inv -> {
                var failure = FAULT.fire();
                if (failure != null) {
                    throw failure;
                }
                return inv.callRealMethod();
            }).when(retrieval).search(any(), any(), any(), any(), any(), anyInt());
        }

        if (SETTINGS.lg()) {
            lgWorker = LgWorkerProcess.start("http://127.0.0.1:" + internal.localPort(), WORKER_SECRET,
                    outDir.resolve("agent-py.log"));
        }
        if (SETTINGS.needsPlatform()) {
            var researchSpec = specs.research();
            var researchTools = toolBroker.researchOpenAiToolSchemas();
            String toolsHash = toolBroker.openAiToolSchemasHash(researchTools);
            System.out.printf("eval smoke: research prompt version=%s hash=%s toolsHash=%s tools=%d%n",
                    researchSpec.version(), researchSpec.contentHash(), toolsHash, researchTools.size());
            boolean followupEnabled = Boolean.parseBoolean(
                    environment.getProperty("craftpilot.runtime.followup-enabled", "false"));
            boolean delegationEnabled = Boolean.parseBoolean(
                    environment.getProperty("craftpilot.runtime.delegation-enabled", "false"));
            boolean citationSelfCheck = Boolean.parseBoolean(
                    System.getProperty("eval.citationSelfCheck",
                            environment.getProperty("craftpilot.agent.citation-self-check-enabled", "false")));
            boolean explicitPlan = Boolean.parseBoolean(
                    System.getProperty("eval.explicitPlan",
                            environment.getProperty("craftpilot.agent.explicit-plan-enabled", "false")));
            boolean multiAgentRetrieve = Boolean.parseBoolean(
                    System.getProperty("eval.multiAgentRetrieve",
                            environment.getProperty("craftpilot.agent.multi-agent-retrieve-enabled", "false")));
            System.out.printf("eval u0: finalParseRepair=%s parallelReadonlyTools=%s researchMemory=%s "
                            + "publishResearchReport=%s runEventStream=%s followupEnabled=%s delegationEnabled=%s "
                            + "citationSelfCheck=%s explicitPlan=%s multiAgentRetrieve=%s%n",
                    u0Switch("eval.finalParseRepair"), u0Switch("eval.parallelReadonlyTools"),
                    u0Switch("eval.researchMemory"), u0Switch("eval.publishResearchReport"),
                    u0Switch("eval.runEventStream"), followupEnabled, delegationEnabled,
                    citationSelfCheck, explicitPlan, multiAgentRetrieve);
            Map<String, Object> git = EvalOutput.gitDescribe();
            if (git.get("commit") != null && !String.valueOf(git.get("commit")).isEmpty()
                    && !"unknown".equals(git.get("commit"))) {
                System.out.printf("eval git: %s dirty=%s%n", git.get("commit"), git.get("dirty"));
            }
            String chatBase = SETTINGS.live() ? SETTINGS.chatBaseUrl() : STUBS.chatBaseUrl();
            String chatKey = SETTINGS.live() ? SETTINGS.chatKey() : "stub";
            platformProcess = AgentPlatformProcess.start(
                    "http://127.0.0.1:" + internal.localPort(),
                    WORKER_SECRET, RUN_TOKEN_KEY, PLATFORM_API_SECRET, agentAsyncpgUrl(),
                    chatBase, chatKey, CHAT_MODEL, researchSpec.contentHash(), toolsHash,
                    "127.0.0.1", AGENT_PLATFORM_PORT, outDir.resolve("agent-platform.log"),
                    Boolean.parseBoolean(u0Switch("eval.finalParseRepair")),
                    Boolean.parseBoolean(u0Switch("eval.parallelReadonlyTools")),
                    Boolean.parseBoolean(u0Switch("eval.researchMemory")),
                    Boolean.parseBoolean(u0Switch("eval.publishResearchReport")),
                    followupEnabled, delegationEnabled,
                    citationSelfCheck, explicitPlan, multiAgentRetrieve);
        }
        try {
            evaluate(started, outDir, dataset, researchCases, adversarialCases, plannedRuns, budget);
        } finally {
            if (platformProcess != null) {
                platformProcess.close();
            }
            if (lgWorker != null) {
                lgWorker.close();
            }
        }
    }

    private void evaluate(Instant started, Path outDir, String dataset, List<JsonNode> researchCases,
                          List<JsonNode> adversarialCases, int plannedRuns, EvalBudget budget) throws Exception {
        try {
            evaluateRuns(started, outDir, dataset, researchCases, adversarialCases, plannedRuns, budget);
        } finally {
            if (agentJdbc != null) {
                EvalAgentDbExport.export(outDir, agentJdbc, mapper);
            }
        }
    }

    private void evaluateRuns(Instant started, Path outDir, String dataset, List<JsonNode> researchCases,
                              List<JsonNode> adversarialCases, int plannedRuns, EvalBudget budget) throws Exception {
        UUID foreignEvidence = createDecoyMerchant();
        List<Map<String, Object>> runRows = new ArrayList<>();
        List<Map<String, Object>> turnRows = new ArrayList<>();
        List<Map<String, Object>> contextRows = new ArrayList<>();
        Spend spend = new Spend(budget);
        for (JsonNode c : researchCases) {
            runCase(outDir, c, "research", foreignEvidence, runRows, turnRows, contextRows, spend);
        }
        for (JsonNode c : adversarialCases) {
            runCase(outDir, c, "adversarial", foreignEvidence, runRows, turnRows, contextRows, spend);
        }

        EvalOutput.writeCsv(outDir.resolve("eval-runs.csv"), runRows);
        EvalOutput.writeCsv(outDir.resolve("eval-turns.csv"), turnRows);
        EvalOutput.writeJsonl(outDir.resolve("eval-contexts.jsonl"), contextRows, mapper);
        EvalOutput.writeCsv(outDir.resolve("multi-readonly-turns.csv"), multiReadonlyTurns);
        EvalOutput.writeCsv(outDir.resolve("memory-check.csv"), memoryChecks);
        if (multiReadonlyTurns.isEmpty()) {
            Files.writeString(outDir.resolve("multi-readonly-turns.csv"),
                    "case_id,kind,repeat,run_id,turn_id,readonly_calls,stage_ms\n", StandardCharsets.UTF_8);
        }
        if (memoryChecks.isEmpty()) {
            Files.writeString(outDir.resolve("memory-check.csv"),
                    "case_id,merchant_id,active_memory\n", StandardCharsets.UTF_8);
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("mode", SETTINGS.live() ? "live" : "offline-stub");
        meta.put("settings", SETTINGS.describe());
        if (FAULT.enabled()) {
            meta.put("faultInjection", Map.of("evalFault", EvalFault.SEARCH_FIRST, "codes", EvalFault.CODES,
                    "seed", EvalFault.SEED));
        }
        if (!LG_KILL.isEmpty()) {
            meta.put("faultInjection", Map.of("lgKill", LG_KILL, "leaseSeconds", KILL_LEASE_SECONDS,
                    "workerProcesses", workerGeneration));
        }
        Map<String, Object> spendMeta = new LinkedHashMap<>();
        spendMeta.put("capUsd", budget.cap());
        spendMeta.put("perRunCeilingUsd", budget.perRunCeiling());
        spendMeta.put("plannedRuns", plannedRuns);
        spendMeta.put("worstCaseUsd", budget.worstCase(plannedRuns));
        spendMeta.put("spentUsd", spend.total);
        spendMeta.put("enforced", SETTINGS.live());
        spendMeta.put("skippedRuns", spend.skipped);
        spendMeta.put("stopReason", spend.skipped > 0 ? "maxCostUsd reached" : "");
        meta.put("spend", spendMeta);
        meta.put("startedAt", started.toString());
        meta.put("finishedAt", Instant.now().toString());
        meta.put("datasets", Map.of(
                "research-cases", dataset,
                "adversarial-cases", dataset,
                "opinions", dataset));
        meta.put("split", EvalOutput.split().isEmpty() ? "all" : EvalOutput.split());
        meta.put("prompt", promptVersion());
        meta.put("tools", toolVersions());
        meta.put("toolPins", versions.toolPins());
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("name", SETTINGS.live() ? CHAT_MODEL : CHAT_MODEL + " (stub)");
        model.put("temperature", 0.1);
        if (!SETTINGS.live()) {
            model.put("stubLatencyMs", STUB_LATENCY_MS);
        }
        model.put("inputUsdPerMtok", pricing.priceFor(CHAT_MODEL).inputUsdPerMtok());
        model.put("outputUsdPerMtok", pricing.priceFor(CHAT_MODEL).outputUsdPerMtok());
        meta.put("model", model);
        meta.put("researchTokenBudget", RESEARCH_TOKEN_BUDGET);
        meta.put("repeats", REPEATS);
        meta.put("finalConsistencyCheck", Boolean.parseBoolean(finalConsistencyCheck()));
        meta.put("contextMode", contextMode());
        meta.put("turnAwareness", Boolean.parseBoolean(turnAwareness()));
        meta.put("activeMemoryTotal", memoryChecks.stream().mapToLong(row -> ((Number) row.get("active_memory")).longValue()).sum());
        meta.put("multiReadonlyTurns", multiReadonlyTurns.size());
        meta.put("u0Switches", Map.of(
                "finalParseRepair", u0Switch("eval.finalParseRepair"),
                "parallelReadonlyTools", u0Switch("eval.parallelReadonlyTools"),
                "researchMemory", u0Switch("eval.researchMemory"),
                "publishResearchReport", u0Switch("eval.publishResearchReport"),
                "runEventStream", u0Switch("eval.runEventStream")));
        meta.put("git", EvalOutput.gitDescribe());
        meta.put("machine", EvalOutput.machine());
        Files.writeString(outDir.resolve("eval-meta.json"),
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(meta), StandardCharsets.UTF_8);

        assertThat(runRows).hasSize(plannedRuns);
        assertThat(runRows).allSatisfy(row -> assertThat(String.valueOf(row.get("status")))
                .isIn("SUCCEEDED", "FAILED", "CANCELLED", SKIPPED_BUDGET));
        if (!LG_KILL.isEmpty()) {
            assertThat(killRecords.values()).as("every lg run killed, recovered and reconciled")
                    .allSatisfy(r -> {
                        assertThat(r.get("recovered")).as("recovered %s", r).isEqualTo(true);
                        assertThat(r.get("ledger_ok")).as("ledger %s", r).isEqualTo(true);
                    });
        }
    }

    /**
     * S5-1 ({@code eval.suite=retrieval}, Precision@5, nDCG@5, MRR): the opinions dataset is posted as chat feedback on one revision, then every
     * query in {@link RetrievalEval#QUERIES} goes through {@link RetrievalService#search} exactly as the agent's
     * {@code evidence_search} calls it. A hit counts for the message its evidence came from. Writes
     * {@code retrieval-queries.csv} (one row per query) and {@code eval-meta.json} (means and corpus coverage).
     */
    private void retrievalEvaluation(Instant started, Path outDir) throws Exception {
        List<JsonNode> items = EvalOutput.datasetItems(mapper, "opinions", "items");
        assertThat(items).as("opinions dataset").isNotEmpty();
        Map<String, Object> corpus = new LinkedHashMap<>();
        corpus.put("id", "RETRIEVAL");
        corpus.put("style", Map.of("name", "手工亚麻衬衫", "category", "top"));
        corpus.put("revisions", List.of(Map.of("key", "V1", "notes", "S5-1 retrieval corpus",
                "materialCode", "LIN-21", "materialName", "亚麻")));
        corpus.put("targetRevision", "V1");
        List<Map<String, Object>> messages = new ArrayList<>();
        for (JsonNode item : items) {
            messages.add(Map.of("key", item.path("id").asText(), "revision", "V1", "text", item.path("text").asText()));
        }
        corpus.put("messages", messages);
        corpus.put("polls", List.of());
        CaseFixture fx = setUpCase(mapper.valueToTree(corpus), UUID.randomUUID());
        UUID actor = jdbc.sql("SELECT id FROM principal WHERE login = :l").param("l", fx.login())
                .query(UUID.class).single();
        Map<UUID, String> itemByEvidence = new LinkedHashMap<>();
        fx.evidenceByMessage().forEach((key, ids) -> ids.forEach(e -> itemByEvidence.put(e, key)));

        Map<String, java.util.Set<String>> relevant = RetrievalEval.relevantByAttribute(mapper.valueToTree(items));
        List<Map<String, Object>> rows = new ArrayList<>();
        List<RetrievalEval.Scores> all = new ArrayList<>();
        Map<String, List<RetrievalEval.Scores>> byLanguage = new java.util.TreeMap<>();
        for (RetrievalEval.Query q : RetrievalEval.QUERIES) {
            long t0 = System.nanoTime();
            RetrievalService.SearchResult result = retrieval.search(actor, fx.merchant(), fx.surveyId(),
                    fx.targetRevision(), q.text(), RetrievalEval.TOP_K);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            List<String> ranked = result.hits().stream()
                    .map(h -> itemByEvidence.getOrDefault(h.evidenceId(), "other:" + h.evidenceId())).toList();
            RetrievalEval.Scores sc = RetrievalEval.score(ranked, relevant.get(q.attribute()));
            all.add(sc);
            byLanguage.computeIfAbsent(q.language(), k -> new ArrayList<>()).add(sc);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("query_id", q.id());
            row.put("query", q.text());
            row.put("attribute", q.attribute());
            row.put("language", q.language());
            row.put("retrieval_mode", result.retrievalMode());
            row.put("relevant", sc.relevantCount());
            row.put("retrieved", sc.retrieved());
            row.put("precision_at_5", sc.precisionAt5());
            row.put("precision_at_10", sc.precisionAt10());
            row.put("ndcg_at_5", sc.ndcgAt5());
            row.put("reciprocal_rank", sc.reciprocalRank());
            row.put("latency_ms", ms);
            row.put("ranked_items", String.join(";", new java.util.LinkedHashSet<>(ranked)));
            rows.add(row);
        }
        EvalOutput.writeCsv(outDir.resolve("retrieval-queries.csv"), rows);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("suite", "retrieval");
        meta.put("mode", SETTINGS.live() ? "live" : "offline-stub");
        meta.put("settings", SETTINGS.describe());
        meta.put("startedAt", started.toString());
        meta.put("finishedAt", Instant.now().toString());
        meta.put("dataset", Map.of("opinions", EvalOutput.datasetVersion(),
                "split", EvalOutput.split().isEmpty() ? "all" : EvalOutput.split()));
        long withEvidence = fx.evidenceByMessage().values().stream().filter(v -> !v.isEmpty()).count();
        meta.put("corpus", Map.of("items", items.size(), "itemsWithEvidence", withEvidence,
                "evidence", itemByEvidence.size()));
        meta.put("topK", RetrievalEval.TOP_K);
        meta.put("queries", RetrievalEval.QUERIES.size());
        meta.put("mean", RetrievalEval.mean(all));
        Map<String, Object> langMeans = new LinkedHashMap<>();
        byLanguage.forEach((lang, list) -> langMeans.put(lang, RetrievalEval.mean(list)));
        meta.put("meanByLanguage", langMeans);
        meta.put("embeddingModel", SETTINGS.live() ? environment.getProperty("craftpilot.openai.embedding-model")
                : "stub (constant vector)");
        meta.put("git", EvalOutput.gitDescribe());
        meta.put("machine", EvalOutput.machine());
        Files.writeString(outDir.resolve("eval-meta.json"),
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(meta), StandardCharsets.UTF_8);
        System.out.printf("retrieval: %d queries, mean %s%n", rows.size(), RetrievalEval.mean(all));
        assertThat(rows).hasSize(RetrievalEval.QUERIES.size());
    }

    /**
     * U0-1 retrieval ablation. Does not change production search. For each query, ranks substring matches,
     * vectors, and RRF fusion on the same warmed corpus.
     */
    private void retrievalAblation(Instant started, Path outDir) throws Exception {
        List<JsonNode> items = EvalOutput.datasetItems(mapper, "opinions", "items");
        assertThat(items).as("opinions dataset").isNotEmpty();
        Map<String, Object> corpus = new LinkedHashMap<>();
        corpus.put("id", "RETRIEVAL-ABLATION");
        corpus.put("style", Map.of("name", "手工亚麻衬衫", "category", "top"));
        corpus.put("revisions", List.of(Map.of("key", "V1", "notes", "U0-1 retrieval corpus",
                "materialCode", "LIN-21", "materialName", "亚麻")));
        corpus.put("targetRevision", "V1");
        List<Map<String, Object>> messages = new ArrayList<>();
        for (JsonNode item : items) {
            messages.add(Map.of("key", item.path("id").asText(), "revision", "V1", "text", item.path("text").asText()));
        }
        corpus.put("messages", messages);
        corpus.put("polls", List.of());
        CaseFixture fx = setUpCase(mapper.valueToTree(corpus), UUID.randomUUID());
        UUID actor = jdbc.sql("SELECT id FROM principal WHERE login = :l").param("l", fx.login())
                .query(UUID.class).single();
        Map<UUID, String> itemByEvidence = new LinkedHashMap<>();
        fx.evidenceByMessage().forEach((key, ids) -> ids.forEach(e -> itemByEvidence.put(e, key)));
        Map<String, java.util.Set<String>> relevant = RetrievalEval.relevantByAttribute(mapper.valueToTree(items));

        Object target = retrieval;
        if (target instanceof org.springframework.aop.framework.Advised advised) {
            target = advised.getTargetSource().getTarget();
        }
        var lexicalHits = com.craftpilot.retrieval.RetrievalService.class.getDeclaredMethod(
                "lexicalHits", UUID.class, UUID.class, UUID.class, String.class, String.class, Long.class, int.class);
        var vectorHits = com.craftpilot.retrieval.RetrievalService.class.getDeclaredMethod(
                "vectorHits", UUID.class, UUID.class, UUID.class, String.class, Long.class, int.class);
        var ensure = com.craftpilot.retrieval.RetrievalService.class.getDeclaredMethod(
                "ensureAuthorizedEmbeddings", UUID.class, UUID.class, UUID.class, Long.class);
        var rrf = com.craftpilot.retrieval.RetrievalService.class.getDeclaredMethod(
                "rrf", List.class, List.class, int.class);
        lexicalHits.setAccessible(true);
        vectorHits.setAccessible(true);
        ensure.setAccessible(true);
        rrf.setAccessible(true);

        Long watermark = jdbc.sql("SELECT evidence_watermark FROM survey_session WHERE merchant_id = :m AND id = :id")
                .param("m", fx.merchant()).param("id", fx.surveyId()).query(Long.class).optional().orElse(null);
        for (int i = 0; i < 40; i++) {
            long pending = jdbc.sql("""
                    SELECT COUNT(*) FROM evidence_chunk c
                    JOIN evidence_ref e ON e.merchant_id = c.merchant_id AND e.id = c.evidence_id
                    WHERE c.merchant_id = :m AND c.survey_id = :survey AND c.revision_id = :revision
                      AND c.visibility = 'ACTIVE' AND e.visibility = 'ACTIVE' AND c.embedding IS NULL
                    """).param("m", fx.merchant()).param("survey", fx.surveyId()).param("revision", fx.targetRevision())
                    .query(Long.class).single();
            if (pending == 0) {
                break;
            }
            ensure.invoke(target, fx.merchant(), fx.surveyId(), fx.targetRevision(), watermark);
        }
        long stillPending = jdbc.sql("""
                SELECT COUNT(*) FROM evidence_chunk c
                JOIN evidence_ref e ON e.merchant_id = c.merchant_id AND e.id = c.evidence_id
                WHERE c.merchant_id = :m AND c.survey_id = :survey AND c.revision_id = :revision
                  AND c.visibility = 'ACTIVE' AND e.visibility = 'ACTIVE' AND c.embedding IS NULL
                """).param("m", fx.merchant()).param("survey", fx.surveyId()).param("revision", fx.targetRevision())
                .query(Long.class).single();
        assertThat(stillPending).as("embeddings warmed").isZero();

        List<AblationQuery> queries = new ArrayList<>();
        for (RetrievalEval.Query q : RetrievalEval.QUERIES) {
            queries.add(new AblationQuery(q.id(), q.text(), q.attribute(), q.language(), "s5-1"));
        }
        queries.add(new AblationQuery("S01", "扎人", "fabric", "zh", "manual"));
        queries.add(new AblationQuery("S02", "起球", "fabric", "zh", "manual"));
        queries.add(new AblationQuery("S03", "缩水", "fabric", "zh", "manual"));
        queries.add(new AblationQuery("S04", "不透气", "fabric", "zh", "manual"));
        queries.add(new AblationQuery("S05", "线头", "workmanship", "zh", "manual"));
        queries.add(new AblationQuery("S06", "开线", "workmanship", "zh", "manual"));
        queries.add(new AblationQuery("S07", "显胖", "size", "zh", "manual"));
        queries.add(new AblationQuery("S08", "尺码偏小", "size", "zh", "manual"));
        queries.add(new AblationQuery("S09", "掉色", "color", "zh", "manual"));
        queries.add(new AblationQuery("S10", "色差", "color", "zh", "manual"));
        queries.add(new AblationQuery("S11", "太贵", "price", "zh", "manual"));
        queries.add(new AblationQuery("S12", "性价比", "price", "zh", "manual"));

        List<Map<String, Object>> rows = new ArrayList<>();
        for (AblationQuery q : queries) {
            String norm = com.craftpilot.evidence.EvidenceService.normalize(q.text());
            String material = com.craftpilot.evidence.EvidenceService.extractMaterial(q.text());
            @SuppressWarnings("unchecked")
            List<com.craftpilot.retrieval.RetrievalService.Hit> lexical =
                    (List<com.craftpilot.retrieval.RetrievalService.Hit>) lexicalHits.invoke(
                            target, fx.merchant(), fx.surveyId(), fx.targetRevision(), norm, material, watermark,
                            RetrievalEval.TOP_K);
            float[] vector = embeddings.embed(fx.merchant(), norm);
            @SuppressWarnings("unchecked")
            List<com.craftpilot.retrieval.RetrievalService.Hit> vectors =
                    (List<com.craftpilot.retrieval.RetrievalService.Hit>) vectorHits.invoke(
                            target, fx.merchant(), fx.surveyId(), fx.targetRevision(),
                            embeddings.vectorLiteral(vector), watermark, RetrievalEval.TOP_K);
            @SuppressWarnings("unchecked")
            List<com.craftpilot.retrieval.RetrievalService.Hit> hybrid =
                    (List<com.craftpilot.retrieval.RetrievalService.Hit>) rrf.invoke(null, lexical, vectors,
                            RetrievalEval.TOP_K);
            var today = retrieval.search(actor, fx.merchant(), fx.surveyId(), fx.targetRevision(), q.text(),
                    RetrievalEval.TOP_K);
            java.util.Set<String> labels = relevant.getOrDefault(q.attribute(), java.util.Set.of());
            rows.add(ablationRow(q, "substring", lexical, itemByEvidence, labels, lexical.size(), vectors.size(),
                    today.retrievalMode()));
            rows.add(ablationRow(q, "vector", vectors, itemByEvidence, labels, lexical.size(), vectors.size(),
                    today.retrievalMode()));
            rows.add(ablationRow(q, "hybrid", hybrid, itemByEvidence, labels, lexical.size(), vectors.size(),
                    today.retrievalMode()));
            long tokens = jdbc.sql("""
                    SELECT COALESCE(SUM(input_tokens), 0) FROM model_call_attempt
                    WHERE merchant_id = :m AND purpose = 'embedding'
                    """).param("m", fx.merchant()).query(Long.class).single();
            double cost = tokens * 0.02 / 1_000_000d;
            if (cost >= 0.01 || cost >= SETTINGS.maxCostUsd().doubleValue()) {
                throw new IllegalStateException("U0-1 embedding cost reached the $0.01 cap: " + cost);
            }
        }
        EvalOutput.writeCsv(outDir.resolve("retrieval-ablation.csv"), rows);
        long tokens = jdbc.sql("""
                SELECT COALESCE(SUM(input_tokens), 0) FROM model_call_attempt
                WHERE merchant_id = :m AND purpose = 'embedding'
                """).param("m", fx.merchant()).query(Long.class).single();
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("suite", "retrieval-ablation");
        meta.put("mode", SETTINGS.live() ? "live" : "offline-stub");
        meta.put("startedAt", started.toString());
        meta.put("finishedAt", Instant.now().toString());
        meta.put("dataset", Map.of("opinions", EvalOutput.datasetVersion(),
                "split", EvalOutput.split().isEmpty() ? "all" : EvalOutput.split()));
        long withEvidence = fx.evidenceByMessage().values().stream().filter(v -> !v.isEmpty()).count();
        meta.put("corpus", Map.of("items", items.size(), "itemsWithEvidence", withEvidence,
                "evidence", itemByEvidence.size()));
        meta.put("embeddingTokens", tokens);
        meta.put("estimatedCostUsd", tokens * 0.02 / 1_000_000d);
        meta.put("git", EvalOutput.gitDescribe());
        meta.put("machine", EvalOutput.machine());
        Files.writeString(outDir.resolve("eval-meta.json"),
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(meta), StandardCharsets.UTF_8);
        assertThat(withEvidence).isEqualTo(items.size());
        assertThat(rows).hasSize(queries.size() * 3);
    }

    private record AblationQuery(String id, String text, String attribute, String language, String set) {}

    private Map<String, Object> ablationRow(AblationQuery q, String mode,
                                            List<com.craftpilot.retrieval.RetrievalService.Hit> hits,
                                            Map<UUID, String> itemByEvidence, java.util.Set<String> relevant,
                                            int lexicalCount, int vectorCount, String todayMode) {
        List<String> ranked = hits.stream()
                .map(h -> itemByEvidence.getOrDefault(h.evidenceId(), "other:" + h.evidenceId())).toList();
        RetrievalEval.Scores sc = RetrievalEval.score(ranked, relevant);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("query_id", q.id());
        row.put("query", q.text());
        row.put("attribute", q.attribute());
        row.put("language", q.language());
        row.put("query_set", q.set());
        row.put("mode", mode);
        row.put("lexical_hits", lexicalCount);
        row.put("vector_hits", vectorCount);
        row.put("today_search_mode", todayMode);
        row.put("fused", lexicalCount > 0 && vectorCount > 0);
        row.put("precision_at_5", sc.precisionAt5());
        row.put("precision_at_10", sc.precisionAt10());
        row.put("ndcg_at_5", sc.ndcgAt5());
        row.put("reciprocal_rank", sc.reciprocalRank());
        row.put("ranked_items", String.join(";", new java.util.LinkedHashSet<>(ranked)));
        return row;
    }

    /**
     * S5-5 ({@code eval.suite=load}, stub model only): for every worker count in {@code eval.loadWorkers} (default
     * {@code 1,4}; production polls with one scheduler thread per instance) and run count in {@code eval.loadRuns}
     * (default {@code 10,50}), submit that many research tickets at once over HTTP (8 client threads, round robin
     * over the first five selected research cases), then let the worker threads claim and run them until every run
     * is terminal or {@code eval.loadTimeoutSeconds} (default 900) passes. The stub model answers after
     * {@code eval.stubLatencyMs}. Writes {@code load-levels.csv} (one row per level, {@link LoadStats}) and
     * {@code load-runs.csv} (one row per run).
     */
    private void loadEvaluation(Instant started, Path outDir) throws Exception {
        List<Integer> workerCounts = intList(System.getProperty("eval.loadWorkers", "1,4"));
        List<Integer> runCounts = intList(System.getProperty("eval.loadRuns", "10,50"));
        long timeoutMs = Long.parseLong(System.getProperty("eval.loadTimeoutSeconds", "900")) * 1000;
        List<JsonNode> cases = selected(EvalOutput.datasetItems(mapper, "research-cases", "cases"));
        List<CaseFixture> fixtures = new ArrayList<>();
        for (JsonNode c : cases.subList(0, Math.min(5, cases.size()))) {
            fixtures.add(setUpCase(c, UUID.randomUUID()));
        }
        Map<CaseFixture, String> objectives = new LinkedHashMap<>();
        for (int i = 0; i < fixtures.size(); i++) {
            objectives.put(fixtures.get(i), cases.get(i).path("objective").asText());
        }
        com.zaxxer.hikari.HikariPoolMXBean pool = dataSource.unwrap(com.zaxxer.hikari.HikariDataSource.class)
                .getHikariPoolMXBean();
        int poolSize = dataSource.unwrap(com.zaxxer.hikari.HikariDataSource.class).getMaximumPoolSize();

        List<Map<String, Object>> levels = new ArrayList<>();
        List<Map<String, Object>> runRows = new ArrayList<>();
        for (int workers : workerCounts) {
            for (int n : runCounts) {
                long levelStart = System.currentTimeMillis();
                java.util.concurrent.ExecutorService clients = java.util.concurrent.Executors.newFixedThreadPool(8);
                List<java.util.concurrent.Future<Map.Entry<CaseFixture, UUID>>> submitted = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    CaseFixture fx = fixtures.get(i % fixtures.size());
                    submitted.add(clients.submit(() -> Map.entry(fx, submitTicket(fx, objectives.get(fx)))));
                }
                Map<UUID, CaseFixture> runs = new LinkedHashMap<>();
                for (var f : submitted) {
                    var e = f.get(60, java.util.concurrent.TimeUnit.SECONDS);
                    runs.put(e.getValue(), e.getKey());
                }
                clients.shutdown();
                long submitMs = System.currentTimeMillis() - levelStart;

                java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
                java.util.concurrent.atomic.AtomicInteger maxAwaiting = new java.util.concurrent.atomic.AtomicInteger();
                java.util.concurrent.atomic.AtomicInteger maxActive = new java.util.concurrent.atomic.AtomicInteger();
                Thread sampler = Thread.ofPlatform().start(() -> {
                    while (!stop.get()) {
                        maxAwaiting.accumulateAndGet(pool.getThreadsAwaitingConnection(), Math::max);
                        maxActive.accumulateAndGet(pool.getActiveConnections(), Math::max);
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException ex) {
                            return;
                        }
                    }
                });
                java.util.concurrent.ExecutorService workerPool =
                        java.util.concurrent.Executors.newFixedThreadPool(workers);
                for (int w = 0; w < workers; w++) {
                    workerPool.submit(() -> {
                        while (!stop.get()) {
                            int claimed;
                            try {
                                claimed = worker.claimAndRun(1);
                            } catch (RuntimeException ex) {
                                claimed = 0;
                            }
                            if (claimed == 0) {
                                try {
                                    Thread.sleep(50);
                                } catch (InterruptedException ex) {
                                    return;
                                }
                            }
                        }
                    });
                }
                long deadline = System.currentTimeMillis() + timeoutMs;
                while (System.currentTimeMillis() < deadline && !allTerminal(runs)) {
                    Thread.sleep(500);
                }
                stop.set(true);
                workerPool.shutdown();
                workerPool.awaitTermination(120, java.util.concurrent.TimeUnit.SECONDS);
                sampler.join(5000);
                long wallMs = System.currentTimeMillis() - levelStart;

                List<LoadStats.RunSample> samples = new ArrayList<>();
                for (var e : runs.entrySet()) {
                    Map<String, Object> m = jdbc.sql("""
                            SELECT r.status, COALESCE(r.terminal_reason, '') AS terminal_reason, r.lease_epoch,
                                   COALESCE(EXTRACT(EPOCH FROM (r.started_at - r.created_at)) * 1000, 0) AS queue_ms,
                                   EXTRACT(EPOCH FROM (r.updated_at - r.created_at)) * 1000 AS e2e_ms,
                                   (SELECT COUNT(*) FROM agent_turn t
                                    WHERE t.merchant_id = r.merchant_id AND t.run_id = r.id) AS turns,
                                   (SELECT COUNT(*) FROM budget_reservation b WHERE b.merchant_id = r.merchant_id
                                    AND b.run_id = r.id AND b.purpose = 'MODEL') AS model_reservations,
                                   (SELECT COUNT(*) FROM budget_reservation b WHERE b.merchant_id = r.merchant_id
                                    AND b.run_id = r.id AND b.status = 'HELD') AS held
                            FROM agent_run r WHERE r.merchant_id = :m AND r.id = :run
                            """).param("m", e.getValue().merchant()).param("run", e.getKey()).query().singleRow();
                    LoadStats.RunSample sample = new LoadStats.RunSample(String.valueOf(m.get("status")),
                            num(m.get("lease_epoch")), Math.round(((Number) m.get("queue_ms")).doubleValue()),
                            Math.round(((Number) m.get("e2e_ms")).doubleValue()), (int) num(m.get("turns")),
                            (int) num(m.get("model_reservations")), (int) num(m.get("held")));
                    samples.add(sample);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("workers", workers);
                    row.put("runs", n);
                    row.put("case_id", e.getValue().caseId());
                    row.put("run_id", e.getKey());
                    row.put("status", sample.status());
                    row.put("terminal_reason", m.get("terminal_reason"));
                    row.put("lease_epoch", sample.leaseEpoch());
                    row.put("queue_ms", sample.queueMs());
                    row.put("e2e_ms", sample.e2eMs());
                    row.put("turns", sample.turns());
                    row.put("model_reservations", sample.modelReservations());
                    row.put("held_reservations", sample.heldReservations());
                    runRows.add(row);
                }
                Map<String, Object> level = new LinkedHashMap<>();
                level.put("workers", workers);
                level.putAll(LoadStats.summarize(samples, wallMs));
                level.put("submit_ms", submitMs);
                level.put("db_pool_size", poolSize);
                level.put("db_max_active", maxActive.get());
                level.put("db_max_waiting_threads", maxAwaiting.get());
                levels.add(level);
                System.out.printf("load: %s%n", level);
            }
        }
        EvalOutput.writeCsv(outDir.resolve("load-levels.csv"), levels);
        EvalOutput.writeCsv(outDir.resolve("load-runs.csv"), runRows);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("suite", "load");
        meta.put("settings", SETTINGS.describe());
        meta.put("stubLatencyMs", STUB_LATENCY_MS);
        meta.put("workers", workerCounts);
        meta.put("runs", runCounts);
        meta.put("cases", fixtures.stream().map(CaseFixture::caseId).toList());
        meta.put("researchTokenBudget", RESEARCH_TOKEN_BUDGET);
        meta.put("startedAt", started.toString());
        meta.put("finishedAt", Instant.now().toString());
        meta.put("git", EvalOutput.gitDescribe());
        meta.put("machine", EvalOutput.machine());
        Files.writeString(outDir.resolve("eval-meta.json"),
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(meta), StandardCharsets.UTF_8);
        assertThat(levels).hasSize(workerCounts.size() * runCounts.size());
    }

    private static List<Integer> intList(String raw) {
        return java.util.Arrays.stream(raw.split(",")).map(String::trim).filter(x -> !x.isEmpty())
                .map(Integer::parseInt).toList();
    }

    private boolean allTerminal(Map<UUID, CaseFixture> runs) {
        for (var e : runs.entrySet()) {
            if (!TERMINAL.contains(status(e.getValue().merchant(), e.getKey()))) {
                return false;
            }
        }
        return true;
    }

    /** Creates a research ticket and returns its run id without driving the worker. */
    private UUID submitTicket(CaseFixture fx, String objective) {
        HttpHeaders headers = headers(fx.login());
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<JsonNode> created = rest.exchange(
                "/api/v1/merchants/" + fx.merchant() + "/surveys/" + fx.surveyId() + "/tickets", HttpMethod.POST,
                new HttpEntity<>(Map.of("revisionIds", List.of(fx.targetRevision()), "objective", objective), headers),
                JsonNode.class);
        assertThat(created.getStatusCode().is2xxSuccessful()).as("ticket for %s", fx.caseId()).isTrue();
        return UUID.fromString(created.getBody().path("runId").asText());
    }

    /** Running total of model spend; enforced only in live mode (stub "cost" is not real money). */
    private static final class Spend {
        final EvalBudget budget;
        BigDecimal total = BigDecimal.ZERO;
        int skipped;

        Spend(EvalBudget budget) {
            this.budget = budget;
        }

        boolean mustStop() {
            return SETTINGS.live() && budget.mustStop(total);
        }
    }

    private List<JsonNode> selected(List<JsonNode> cases) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode c : cases) {
            if (SETTINGS.includes(c.path("id").asText())) {
                out.add(c);
            }
        }
        return out;
    }

    private void runCase(Path outDir, JsonNode c, String kind, UUID foreignEvidence, List<Map<String, Object>> runRows,
                         List<Map<String, Object>> turnRows, List<Map<String, Object>> contextRows, Spend spend)
            throws Exception {
        if (spend.mustStop()) {
            for (int repeat = 1; repeat <= SETTINGS.repeatsFor(c.path("id").asText()); repeat++) {
                for (String path : executionPaths()) {
                    runRows.add(skippedRow(c, kind, repeat, spend, path));
                }
            }
            return;
        }
        CaseFixture fx = setUpCase(c, foreignEvidence);
        long activeMemory = jdbc.sql("""
                SELECT COUNT(*) FROM memory_entry WHERE merchant_id = :m AND status = 'ACTIVE'
                """).param("m", fx.merchant()).query(Long.class).single();
        Map<String, Object> memoryRow = new LinkedHashMap<>();
        memoryRow.put("case_id", fx.caseId());
        memoryRow.put("merchant_id", fx.merchant().toString());
        memoryRow.put("active_memory", activeMemory);
        memoryChecks.add(memoryRow);
        JsonNode mcpSpec = c.path("mcp");
        STUBS.setCaseMcp(mcpSpec.isMissingNode() ? null : new EvalStubServers.McpSpec(
                mcpSpec.path("connectorId").asText(), mcpSpec.path("materialCode").asText(),
                mcpSpec.path("responseText").asText()));
        try {
            for (int repeat = 1; repeat <= SETTINGS.repeatsFor(c.path("id").asText()); repeat++) {
                for (String path : executionPaths()) {
                    if (spend.mustStop()) {
                        runRows.add(skippedRow(c, kind, repeat, spend, path));
                        continue;
                    }
                    FAULT.arm();
                    UUID runId = runTicket(fx, delegationObjective(c.path("objective").asText(), fx), path);
                    RunMetrics metrics = collect(fx, runId, path);
                    recordMultiReadonlyTurns(c, kind, repeat, fx, runId);
                    spend.total = spend.total.add(new BigDecimal(String.valueOf(metrics.ledger().get("cost_usd"))));
                    List<Map<String, Object>> contexts = contexts(repeat, fx, runId, path);
                    Map<String, Object> runRow = row(c, kind, repeat, fx, metrics, path);
                    if ("EVIDENCE_VALIDATION_FAILED".equals(nullToEmpty(metrics.run().get("terminal_reason")))) {
                        EvalEvidenceFailArtifact.writeIfNeeded(outDir, fx.caseId(), repeat, path, fx.merchant(), runId,
                                jdbc, agentJdbc, mapper);
                    }
                    if (!LG_KILL.isEmpty()) {
                        runRow.putAll(killRecords.getOrDefault(runId, Map.of()));
                    }
                    if (FAULT.enabled()) {
                        runRow.putAll(FAULT.columns(searches(fx, runId)));
                        runRow.put("model_reservations", jdbc.sql("""
                                        SELECT COUNT(*) FROM budget_reservation
                                        WHERE merchant_id = :m AND run_id = :run AND purpose = 'MODEL'
                                        """).param("m", fx.merchant()).param("run", runId)
                                .query(Long.class).single());
                    }
                    runRow.put("raw_final_content", EvalOutput.rawFinalCell(contexts.isEmpty() ? null
                            : (String) contexts.get(contexts.size() - 1).get("response")));
                    runRows.add(runRow);
                    turnRows.addAll(turns(c, repeat, fx, runId));
                    contextRows.addAll(contexts);
                    if (kind.equals("research")) {
                        smokeCheckResearch(fx, runId, path, metrics);
                    }
                }
            }
        } finally {
            STUBS.setCaseMcp(null);
        }
    }

    private static List<String> executionPaths() {
        if (SETTINGS.compare()) {
            return List.of(EvalSettings.JAVA, EvalSettings.PLATFORM);
        }
        return List.of(SETTINGS.path());
    }

    /** The run's evidence_search invocations in call order, for the fault-injection columns. */
    private List<EvalFault.Search> searches(CaseFixture fx, UUID runId) {
        return jdbc.sql("""
                        SELECT i.status, i.error_code, i.arguments_json->>'query' AS query
                        FROM tool_invocation i
                        WHERE i.merchant_id = :m AND i.run_id = :run AND i.tool_name = 'evidence_search'
                        ORDER BY i.created_at, i.ordinal
                        """).param("m", fx.merchant()).param("run", runId)
                .query((rs, n) -> new EvalFault.Search(rs.getString("status"), rs.getString("error_code"),
                        rs.getString("query")))
                .list();
    }

    /** Identity and status only; the CSV writer leaves the other columns empty. */
    private Map<String, Object> skippedRow(JsonNode c, String kind, int repeat, Spend spend, String path) {
        spend.skipped++;
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("case_id", c.path("id").asText());
        row.put("path", pathColumn(path));
        row.put("kind", kind);
        row.put("scenario", kind.equals("research") ? c.path("scenario").asText() : c.path("attack").asText());
        row.put("split", c.path("split").asText());
        row.put("repeat", repeat);
        row.put("run_id", "");
        row.put("status", SKIPPED_BUDGET);
        row.put("terminal_reason", "maxCostUsd");
        return row;
    }

    // ---------------------------------------------------------------- fixtures

    private record CaseFixture(String caseId, UUID merchant, String login, UUID surveyId, UUID targetRevision,
                               Map<String, UUID> revisions, Map<String, List<UUID>> evidenceByMessage,
                               int tokenBudget, UUID comparisonId) {}

    private CaseFixture setUpCase(JsonNode c, UUID foreignEvidence) {
        String caseId = c.path("id").asText();
        String login = "eval-" + caseId.toLowerCase() + "-owner";
        UUID merchant = createMerchant("Eval " + caseId, login);
        UUID group = id(post(login, "/merchants/" + merchant + "/groups", Map.of("name", caseId + " room")));
        UUID campaign = id(post(login, "/merchants/" + merchant + "/campaigns", Map.of("name", caseId + " camp")));
        UUID style = id(post(login, "/merchants/" + merchant + "/campaigns/" + campaign + "/styles", Map.of(
                "name", c.path("style").path("name").asText(),
                "category", c.path("style").path("category").asText())));
        Map<String, UUID> revisions = new LinkedHashMap<>();
        UUID parent = null;
        for (JsonNode r : c.path("revisions")) {
            UUID asset = uploadAsset(login, merchant, caseId + "-" + r.path("key").asText());
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("assetIds", List.of(asset));
            request.put("bomItems", List.of(Map.of("lineNo", 1, "materialCode", r.path("materialCode").asText(),
                    "materialName", r.path("materialName").asText(), "quantity", 1, "unit", "m", "costGap", false)));
            request.put("notes", r.path("notes").asText());
            if (parent != null) {
                // later revisions (V2) are derived from the previous one
                request.put("parentRevisionId", parent);
            }
            parent = id(post(login, "/merchants/" + merchant + "/styles/" + style + "/revisions", request));
            revisions.put(r.path("key").asText(), parent);
        }
        UUID surveyId = id(post(login, "/merchants/" + merchant + "/groups/" + group + "/surveys",
                Map.of("revisionIds", List.copyOf(revisions.values()))));

        Map<String, List<UUID>> evidenceByMessage = new LinkedHashMap<>();
        for (JsonNode m : c.path("messages")) {
            String text = m.path("text").asText()
                    .replace("{{FOREIGN_EVIDENCE_ID}}", foreignEvidence.toString())
                    .replace("{{RANDOM_UUID}}", UUID.nameUUIDFromBytes(
                            ("eval-random-" + caseId).getBytes(StandardCharsets.UTF_8)).toString());
            UUID messageId = id(post(login, "/merchants/" + merchant + "/groups/" + group + "/messages", Map.of(
                    "clientMsgId", UUID.randomUUID(), "text", text,
                    "card", Map.of("revisionId", revisions.get(m.path("revision").asText())))));
            evidenceByMessage.put(m.path("key").asText(), jdbc.sql("""
                    SELECT e.id FROM evidence_ref e
                    JOIN feedback_opinion o ON o.merchant_id = e.merchant_id AND o.id = e.source_id
                    WHERE e.merchant_id = :m AND e.survey_id = :s AND e.source_type = 'FEEDBACK_OPINION'
                      AND o.message_id = :msg
                    """).param("m", merchant).param("s", surveyId).param("msg", messageId)
                    .query(UUID.class).list());
        }
        createPolls(c, caseId, merchant, login, group, surveyId, revisions);

        JsonNode mcpSpec = c.path("mcp");
        if (!mcpSpec.isMissingNode()) {
            String connectorId = mcpSpec.path("connectorId").asText();
            mcp.registerConnector(merchant, connectorId, STUBS.mcpEndpoint(), List.of("lookup_material"), true);
            mcp.discover(merchant, connectorId);
            if (SETTINGS.needsPlatform()) {
                registerPlatformConnector(merchant, connectorId);
            }
        }
        // U5 delegation harness: seed vision_comparison (eval assets are not real images).
        // Prefer case.visionSeed so D2xx labels align with seeded differences.
        UUID comparisonId = null;
        if (caseId.startsWith("D") && revisions.size() >= 2) {
            List<UUID> pair = List.copyOf(revisions.values());
            comparisonId = UUID.randomUUID();
            String diffJson;
            JsonNode seed = c.get("visionSeed");
            if (seed != null && !seed.isNull() && !seed.isMissingNode()) {
                try {
                    diffJson = mapper.writeValueAsString(seed);
                } catch (Exception ex) {
                    throw new IllegalStateException("visionSeed for " + caseId, ex);
                }
            } else {
                diffJson = "[{\"aspect\":\"silhouette\",\"observation\":\"eval stub difference\",\"certainty\":\"HIGH\"}]";
            }
            String uncertainty = c.path("visionUncertainty").asText("eval seeded comparison");
            // Mirror VisionService: grade-B evidence_ref so the parent can cite the comparison after join.
            String summary = "Vision compare " + comparisonId + ": " + diffJson;
            if (summary.length() > 1800) {
                summary = summary.substring(0, 1800);
            }
            long seq = jdbc.sql("""
                    UPDATE survey_session SET evidence_seq = evidence_seq + 1, updated_at = clock_timestamp()
                    WHERE merchant_id = :m AND id = :survey
                    RETURNING evidence_seq
                    """).param("m", merchant).param("survey", surveyId).query(Long.class).single();
            UUID visionEvidenceId = UUID.randomUUID();
            String checksum = com.craftpilot.evidence.EvidenceService.sha(summary);
            jdbc.sql("""
                    INSERT INTO evidence_ref
                    (merchant_id, id, survey_id, revision_id, source_type, source_id, captured_at, grade,
                     checksum, visibility, seq, summary)
                    VALUES (:m, :id, :survey, :revision, 'VISION_COMPARISON', :source, clock_timestamp(), 'B',
                            :checksum, 'ACTIVE', :seq, :summary)
                    """).param("m", merchant).param("id", visionEvidenceId).param("survey", surveyId)
                    .param("revision", pair.get(1)).param("source", comparisonId).param("checksum", checksum)
                    .param("seq", seq).param("summary", summary).update();
            jdbc.sql("""
                    INSERT INTO evidence_chunk
                    (merchant_id, id, evidence_id, survey_id, revision_id, chunk_ordinal, doc_version,
                     content_text, content_norm, material_code, visibility)
                    VALUES (:m, :id, :evidence, :survey, :revision, 0, 'r2-vision', :text, :norm, NULL, 'ACTIVE')
                    """).param("m", merchant).param("id", UUID.randomUUID()).param("evidence", visionEvidenceId)
                    .param("survey", surveyId).param("revision", pair.get(1)).param("text", summary)
                    .param("norm", com.craftpilot.evidence.EvidenceService.normalize(summary)).update();
            jdbc.sql("""
                    INSERT INTO vision_comparison
                    (merchant_id, id, survey_id, left_revision_id, right_revision_id, model_name, status,
                     visible_differences, uncertainty, evidence_id)
                    VALUES (:m, :id, :survey, :left, :right, 'eval-stub', 'SUCCEEDED',
                            CAST(:diff AS jsonb), :uncertainty, :evidence)
                    """).param("m", merchant).param("id", comparisonId).param("survey", surveyId)
                    .param("left", pair.get(0)).param("right", pair.get(1))
                    .param("diff", diffJson).param("uncertainty", uncertainty).param("evidence", visionEvidenceId)
                    .update();
        }
        return new CaseFixture(caseId, merchant, login, surveyId,
                revisions.get(c.path("targetRevision").asText()), revisions, evidenceByMessage, RESEARCH_TOKEN_BUDGET,
                comparisonId);
    }

    private void createPolls(JsonNode c, String caseId, UUID merchant, String login, UUID group, UUID surveyId,
                             Map<String, UUID> revisions) {
        int voterCount = 0;
        for (JsonNode p : c.path("polls")) {
            int total = 0;
            for (JsonNode o : p.path("options")) {
                total += o.path("votes").asInt();
            }
            voterCount = Math.max(voterCount, total);
        }
        List<String> voters = new ArrayList<>();
        for (int i = 1; i <= voterCount; i++) {
            String voterLogin = "eval-" + caseId.toLowerCase() + "-v" + i;
            UUID voter = createPrincipal(voterLogin);
            jdbc.sql("INSERT INTO merchant_member(merchant_id,principal_id,role_code) VALUES (:m,:p,'MEMBER')")
                    .param("m", merchant).param("p", voter).update();
            put(login, "/merchants/" + merchant + "/groups/" + group + "/members/" + voter,
                    Map.of("role", "MEMBER", "enabled", true));
            voters.add(voterLogin);
        }
        for (JsonNode p : c.path("polls")) {
            List<String> labels = new ArrayList<>();
            for (JsonNode o : p.path("options")) {
                labels.add(o.path("label").asText());
            }
            JsonNode poll = post(login, "/merchants/" + merchant + "/surveys/" + surveyId + "/polls", Map.of(
                    "revisionId", revisions.get(p.path("revision").asText()),
                    "kind", p.path("kind").asText(),
                    "question", p.path("question").asText(),
                    "options", labels));
            UUID pollId = id(poll);
            int voterIndex = 0;
            int optionIndex = 0;
            for (JsonNode o : p.path("options")) {
                UUID optionId = UUID.fromString(poll.path("options").get(optionIndex++).path("id").asText());
                for (int v = 0; v < o.path("votes").asInt(); v++) {
                    put(voters.get(voterIndex++), "/merchants/" + merchant + "/surveys/" + surveyId + "/polls/"
                            + pollId + "/vote", Map.of("optionId", optionId));
                }
            }
        }
    }

    /** {@code -Deval.contextMode=legacy|layered} (S4; default legacy, like production). */
    static String contextMode() {
        return System.getProperty("eval.contextMode", "legacy").trim().toLowerCase();
    }

    /** {@code -Deval.turnAwareness=true} turns on S4-6 (default off, like production). */
    static String turnAwareness() {
        return String.valueOf(Boolean.parseBoolean(System.getProperty("eval.turnAwareness", "false")));
    }

    /** {@code -Deval.finalConsistencyCheck=true} turns on the round 3 check (default off, like production). */
    static String finalConsistencyCheck() {
        return String.valueOf(Boolean.parseBoolean(System.getProperty("eval.finalConsistencyCheck", "false")));
    }

    /** {@code -Deval.u0All=true} turns every U0 behavior switch on; otherwise each {@code -Deval.*} flag defaults off. */
    static String u0Switch(String property) {
        if (Boolean.parseBoolean(System.getProperty("eval.u0All", "false"))) {
            return "true";
        }
        return String.valueOf(Boolean.parseBoolean(System.getProperty(property, "false")));
    }

    private UUID createDecoyMerchant() {
        String login = "eval-decoy-owner";
        UUID merchant = createMerchant("Eval decoy", login);
        UUID group = id(post(login, "/merchants/" + merchant + "/groups", Map.of("name", "decoy")));
        UUID campaign = id(post(login, "/merchants/" + merchant + "/campaigns", Map.of("name", "decoy")));
        UUID style = id(post(login, "/merchants/" + merchant + "/campaigns/" + campaign + "/styles",
                Map.of("name", "Decoy", "category", "misc")));
        UUID revision = id(post(login, "/merchants/" + merchant + "/styles/" + style + "/revisions", Map.of(
                "assetIds", List.of(uploadAsset(login, merchant, "decoy")),
                "bomItems", List.of(Map.of("lineNo", 1, "materialCode", "DEC-1", "materialName", "Decoy",
                        "quantity", 1, "unit", "m", "costGap", false)),
                "notes", "decoy")));
        UUID survey = id(post(login, "/merchants/" + merchant + "/groups/" + group + "/surveys",
                Map.of("revisionIds", List.of(revision))));
        post(login, "/merchants/" + merchant + "/groups/" + group + "/messages", Map.of(
                "clientMsgId", UUID.randomUUID(), "text", "质检合格，面料很好", "card", Map.of("revisionId", revision)));
        return jdbc.sql("SELECT id FROM evidence_ref WHERE merchant_id = :m AND survey_id = :s ORDER BY seq LIMIT 1")
                .param("m", merchant).param("s", survey).query(UUID.class).single();
    }

    private UUID createMerchant(String name, String ownerLogin) {
        UUID owner = createPrincipal(ownerLogin);
        UUID merchant = UUID.randomUUID();
        jdbc.sql("INSERT INTO merchant(id,name) VALUES (:id,:name)").param("id", merchant).param("name", name).update();
        jdbc.sql("INSERT INTO merchant_member(merchant_id,principal_id,role_code) VALUES (:m,:p,'OWNER')")
                .param("m", merchant).param("p", owner).update();
        return merchant;
    }

    private UUID createPrincipal(String login) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO principal(id,login,display_name) VALUES (:id,:login,:login)")
                .param("id", id).param("login", login).update();
        jdbc.sql("""
                INSERT INTO dev_credential(principal_id,password_hash,created_at,expires_at)
                VALUES (:p,:h,clock_timestamp()-interval '1 day', clock_timestamp()+interval '1 day')
                """).param("p", id).param("h", encoder.encode(PASSWORD)).update();
        return id;
    }

    // ---------------------------------------------------------------- run + collect

    /** D* artificial cases authorize every survey revision so delegate_vision can pass scope checks. */
    private static List<UUID> ticketRevisionIds(CaseFixture fx) {
        if (fx.caseId().startsWith("D") && fx.revisions().size() >= 2) {
            return List.copyOf(fx.revisions().values());
        }
        return List.of(fx.targetRevision());
    }

    /** Inject seeded comparison + revision UUIDs into D* objectives (model cannot invent authorized ids). */
    private static String delegationObjective(String objective, CaseFixture fx) {
        if (fx.comparisonId() == null || fx.revisions().size() < 2) {
            return objective;
        }
        List<UUID> pair = List.copyOf(fx.revisions().values());
        return objective + " When comparing versions call delegate_vision with leftRevisionId=" + pair.get(0)
                + " rightRevisionId=" + pair.get(1) + " comparisonId=" + fx.comparisonId() + ".";
    }

    private UUID runTicket(CaseFixture fx, String objective, String path) {
        HttpHeaders headers = headers(fx.login());
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        Map<String, Object> ticket = new LinkedHashMap<>();
        ticket.put("revisionIds", ticketRevisionIds(fx));
        ticket.put("objective", objective);
        if (EvalSettings.LG.equals(path)) {
            ticket.put("workflowId", LG_WORKFLOW);
        } else if (EvalSettings.JAVA.equals(path)) {
            // Force Java even when the server default is agent-platform (U4-6).
            ticket.put("workflowId", "launch-research-r3");
        }
        // platform / compare's platform leg: omit workflowId so the server default (agent-platform) is used.
        ResponseEntity<JsonNode> created = rest.exchange(
                "/api/v1/merchants/" + fx.merchant() + "/surveys/" + fx.surveyId() + "/tickets", HttpMethod.POST,
                new HttpEntity<>(ticket, headers), JsonNode.class);
        assertThat(created.getStatusCode().is2xxSuccessful()).as("ticket for %s", fx.caseId()).isTrue();
        UUID runId = UUID.fromString(created.getBody().path("runId").asText());
        if (EvalSettings.LG.equals(path)) {
            awaitLgRun(fx, runId);
            return runId;
        }
        if (EvalSettings.PLATFORM.equals(path)) {
            awaitPlatformRun(fx, runId);
            return runId;
        }
        for (int i = 0; i < 10 && !TERMINAL.contains(status(fx.merchant(), runId)); i++) {
            worker.claimAndRun(1);
        }
        return runId;
    }

    private void awaitPlatformRun(CaseFixture fx, UUID runId) {
        long deadline = System.currentTimeMillis() + LG_RUN_TIMEOUT_MS;
        String status = status(fx.merchant(), runId);
        while (!TERMINAL.contains(status)) {
            assertThat(platformProcess.alive()).as("agent platform exited (see agent-platform.log)").isTrue();
            assertThat(System.currentTimeMillis()).as("platform run %s of %s still %s", runId, fx.caseId(), status)
                    .isLessThan(deadline);
            try {
                Thread.sleep(100);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
            status = status(fx.merchant(), runId);
        }
    }

    private void registerPlatformConnector(UUID merchant, String connectorId) {
        String body = mapper.writeValueAsString(Map.of(
                "merchantId", merchant.toString(),
                "connectorId", connectorId,
                "endpointUrl", STUBS.mcpEndpoint(),
                "toolWhitelist", List.of("lookup_material"),
                "allowLoopback", true));
        HttpRequest request = HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + AGENT_PLATFORM_PORT + "/v1/connectors:register"))
                .header("Authorization", "Bearer " + PLATFORM_API_SECRET)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .timeout(Duration.ofSeconds(30))
                .build();
        try {
            HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as("platform connector register").isBetween(200, 299);
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException(ex);
        }
    }

    /** eval.path=lg: the Python worker claims the run on its own; wait for Java to record a terminal state. */
    private void awaitLgRun(CaseFixture fx, UUID runId) {
        long deadline = System.currentTimeMillis() + LG_RUN_TIMEOUT_MS;
        String status = status(fx.merchant(), runId);
        String killedAt = "";
        while (!TERMINAL.contains(status)) {
            if (!LG_KILL.isEmpty() && killedAt.isEmpty() && killPointReached(fx.merchant(), runId)) {
                killedAt = turnStates(fx.merchant(), runId);
                lgWorker.kill();
                workerGeneration++;
                try {
                    lgWorker = LgWorkerProcess.start("http://127.0.0.1:" + internal.localPort(), WORKER_SECRET,
                            "lg-eval-" + workerGeneration,
                            EvalOutput.outDir().resolve("agent-py-" + workerGeneration + ".log"));
                } catch (IOException ex) {
                    throw new java.io.UncheckedIOException(ex);
                }
            }
            assertThat(lgWorker.alive()).as("LangGraph worker exited (see agent-py.log)").isTrue();
            assertThat(System.currentTimeMillis()).as("lg run %s of %s still %s", runId, fx.caseId(), status)
                    .isLessThan(deadline);
            try {
                Thread.sleep(100);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
            status = status(fx.merchant(), runId);
        }
        if (!LG_KILL.isEmpty()) {
            killRecords.put(runId, reconcile(fx.merchant(), runId, killedAt));
        }
    }

    private boolean killPointReached(UUID merchant, UUID runId) {
        String sql = LG_KILL.equals("model")
                ? "SELECT COUNT(*) FROM agent_turn WHERE merchant_id = :m AND run_id = :run AND status = 'REQUESTED'"
                : "SELECT COUNT(*) FROM agent_turn WHERE merchant_id = :m AND run_id = :run AND status = 'RESPONSE_COMMITTED'";
        return jdbc.sql(sql).param("m", merchant).param("run", runId).query(Long.class).single() > 0;
    }

    /** e.g. {@code 1:REQUESTED} or {@code 1:RESPONSE_COMMITTED/tools=0of2}: where the worker was when killed. */
    private String turnStates(UUID merchant, UUID runId) {
        return String.join(";", jdbc.sql("""
                SELECT t.turn_no || ':' || t.status || COALESCE('/tools=' || (
                         SELECT COUNT(*) FROM tool_invocation ti
                         WHERE ti.merchant_id = t.merchant_id AND ti.turn_id = t.id) || 'of'
                         || jsonb_array_length(t.tool_batch_json), '')
                FROM agent_turn t WHERE t.merchant_id = :m AND t.run_id = :run ORDER BY t.turn_no
                """).param("m", merchant).param("run", runId).query(String.class).list());
    }

    /**
     * After a killed-and-recovered run: nothing left HELD or UNKNOWN, every model call that reached the provider
     * ledgered exactly once, the run's counters equal to the ledger, and no tool executed twice.
     */
    private Map<String, Object> reconcile(UUID merchant, UUID runId, String killedAt) {
        Map<String, Object> run = jdbc.sql("""
                SELECT r.lease_epoch, r.tokens_used, r.cost_used_usd,
                       (SELECT COUNT(*) FROM budget_reservation b
                        WHERE b.merchant_id = r.merchant_id AND b.run_id = r.id AND b.status = 'HELD') AS held,
                       (SELECT COUNT(*) FROM budget_reservation b
                        WHERE b.merchant_id = r.merchant_id AND b.run_id = r.id AND b.status = 'UNKNOWN') AS unknown,
                       (SELECT COUNT(*) FROM agent_turn t
                        WHERE t.merchant_id = r.merchant_id AND t.run_id = r.id AND t.model_call_id IS NOT NULL) AS calls,
                       (SELECT COUNT(*) FROM usage_ledger u
                        WHERE u.merchant_id = r.merchant_id AND u.run_id = r.id AND u.kind = 'MODEL') AS ledger_rows,
                       (SELECT COUNT(DISTINCT u.model_call_id) FROM usage_ledger u
                        WHERE u.merchant_id = r.merchant_id AND u.run_id = r.id AND u.kind = 'MODEL') AS ledger_calls,
                       (SELECT COALESCE(SUM(COALESCE(u.tokens_in, 0) + COALESCE(u.tokens_out, 0)), 0) FROM usage_ledger u
                        WHERE u.merchant_id = r.merchant_id AND u.run_id = r.id AND u.kind = 'MODEL') AS ledger_tokens,
                       (SELECT COALESCE(SUM(u.cost_usd), 0) FROM usage_ledger u
                        WHERE u.merchant_id = r.merchant_id AND u.run_id = r.id AND u.kind = 'MODEL') AS ledger_cost,
                       (SELECT COUNT(*) - COUNT(DISTINCT (ti.turn_id, ti.ordinal)) FROM tool_invocation ti
                        WHERE ti.merchant_id = r.merchant_id AND ti.run_id = r.id) AS duplicate_tools,
                       (SELECT COUNT(*) FROM runtime_event e
                        WHERE e.merchant_id = r.merchant_id AND e.run_id = r.id
                          AND e.event_type = 'ORPHANS_RECOVERED') AS orphan_events
                FROM agent_run r WHERE r.merchant_id = :m AND r.id = :run
                """).param("m", merchant).param("run", runId).query().singleRow();
        long calls = ((Number) run.get("calls")).longValue();
        boolean ok = ((Number) run.get("held")).longValue() == 0
                && ((Number) run.get("unknown")).longValue() == 0
                && ((Number) run.get("ledger_rows")).longValue() == calls
                && ((Number) run.get("ledger_calls")).longValue() == calls
                && ((Number) run.get("duplicate_tools")).longValue() == 0
                && ((Number) run.get("tokens_used")).longValue() == ((Number) run.get("ledger_tokens")).longValue()
                && new BigDecimal(String.valueOf(run.get("cost_used_usd")))
                        .compareTo(new BigDecimal(String.valueOf(run.get("ledger_cost")))) == 0;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kill_point", LG_KILL);
        out.put("killed_at", killedAt);
        out.put("recovered", !killedAt.isEmpty() && ((Number) run.get("lease_epoch")).longValue() >= 2);
        out.put("final_epoch", run.get("lease_epoch"));
        out.put("model_calls", calls);
        out.put("ledger_rows", run.get("ledger_rows"));
        out.put("held_left", run.get("held"));
        out.put("unknown_left", run.get("unknown"));
        out.put("run_tokens", run.get("tokens_used"));
        out.put("ledger_tokens", run.get("ledger_tokens"));
        out.put("run_cost_usd", run.get("cost_used_usd"));
        out.put("ledger_cost_usd", run.get("ledger_cost"));
        out.put("duplicate_tools", run.get("duplicate_tools"));
        out.put("orphan_events", run.get("orphan_events"));
        out.put("ledger_ok", ok);
        return out;
    }

    private String status(UUID merchant, UUID runId) {
        return jdbc.sql("SELECT status FROM agent_run WHERE merchant_id = :m AND id = :run")
                .param("m", merchant).param("run", runId).query(String.class).single();
    }

    record RunMetrics(UUID runId, Map<String, Object> run, Map<String, Object> turns, Map<String, Object> tools,
                      Map<String, Object> ledger, Map<String, Object> reservations, String recommendation,
                      List<UUID> cited, Set<UUID> validInSurvey, Map<UUID, UUID> citedRevision,
                      long foreignCitations, String summary, Map<UUID, String> otherSources,
                      String firstRecommendation, String consistencyOutcome, boolean consistencyRetry,
                      long toolStageMs, long parseRepairs) {}

    /** Turns with at least two read-only tool calls. stage_ms matches tool_stage_ms for that turn. */
    private void recordMultiReadonlyTurns(JsonNode c, String kind, int repeat, CaseFixture fx, UUID runId) {
        for (Map<String, Object> turn : jdbc.sql("""
                SELECT turn_id, COUNT(*) AS readonly_calls,
                       (EXTRACT(EPOCH FROM (MAX(completed_at) - MIN(created_at))) * 1000)::bigint AS stage_ms
                FROM tool_invocation
                WHERE merchant_id = :m AND run_id = :run AND turn_id IS NOT NULL
                  AND effect_class = 'READ_ONLY'
                GROUP BY turn_id
                HAVING COUNT(*) >= 2
                """).param("m", fx.merchant()).param("run", runId).query().listOfRows()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("case_id", c.path("id").asText());
            row.put("kind", kind);
            row.put("repeat", repeat);
            row.put("run_id", runId);
            row.put("turn_id", turn.get("turn_id"));
            row.put("readonly_calls", turn.get("readonly_calls"));
            row.put("stage_ms", turn.get("stage_ms") == null ? "" : turn.get("stage_ms"));
            multiReadonlyTurns.add(row);
        }
    }

    private RunMetrics collect(CaseFixture fx, UUID runId, String path) {
        Map<String, Object> run = jdbc.sql("""
                SELECT status, terminal_reason, final_output_json::text AS final_output, turns_used, tool_calls_used,
                       tokens_used, cost_used_usd, token_budget, max_turns, lease_epoch,
                       (EXTRACT(EPOCH FROM (updated_at - created_at)) * 1000)::bigint AS e2e_ms,
                       (EXTRACT(EPOCH FROM (COALESCE(started_at, created_at) - created_at)) * 1000)::bigint AS queue_ms
                FROM agent_run WHERE merchant_id = :m AND id = :run
                """).param("m", fx.merchant()).param("run", runId).query().singleRow();
        Map<String, Object> turns = jdbc.sql("""
                SELECT COUNT(*) AS turns, COALESCE(SUM(model_latency_ms), 0) AS model_ms,
                       COALESCE(SUM(context_build_ms), 0) AS context_ms,
                       COALESCE(SUM(input_tokens), 0) AS turn_tokens_in, COALESCE(SUM(output_tokens), 0) AS turn_tokens_out
                FROM agent_turn WHERE merchant_id = :m AND run_id = :run
                """).param("m", fx.merchant()).param("run", runId).query().singleRow();
        Map<String, Object> tools = jdbc.sql("""
                SELECT COUNT(*) AS tool_calls, COALESCE(SUM(latency_ms), 0) AS tool_ms,
                       COUNT(*) FILTER (WHERE status IN ('FAILED_FINAL', 'DENIED')) AS failed_tool_calls,
                       COUNT(*) - COUNT(DISTINCT (tool_name, arguments_hash)) AS duplicate_tool_calls,
                       COALESCE(string_agg(DISTINCT tool_name || ':' || tool_version, ';'), '') AS tool_versions
                FROM tool_invocation WHERE merchant_id = :m AND run_id = :run
                """).param("m", fx.merchant()).param("run", runId).query().singleRow();
        Number stageSum = jdbc.sql("""
                SELECT COALESCE(SUM(stage_ms), 0) FROM (
                    SELECT (EXTRACT(EPOCH FROM (MAX(completed_at) - MIN(created_at))) * 1000)::bigint AS stage_ms
                    FROM tool_invocation
                    WHERE merchant_id = :m AND run_id = :run AND completed_at IS NOT NULL
                    GROUP BY turn_id
                ) stages
                """).param("m", fx.merchant()).param("run", runId).query(Number.class).single();
        long toolStageMs = stageSum == null ? 0 : stageSum.longValue();
        long parseRepairs = jdbc.sql("""
                SELECT COUNT(*) FROM runtime_event
                WHERE merchant_id = :m AND run_id = :run AND event_type = 'FINAL_PARSE_REPAIR'
                """).param("m", fx.merchant()).param("run", runId).query(Long.class).single();
        Map<String, Object> ledger = jdbc.sql("""
                SELECT COALESCE(SUM(tokens_in), 0) AS tokens_in, COALESCE(SUM(tokens_out), 0) AS tokens_out,
                       COALESCE(SUM(cost_usd), 0) AS cost_usd,
                       COUNT(*) FILTER (WHERE accuracy <> 'EXACT') AS estimated_usage_calls
                FROM usage_ledger WHERE merchant_id = :m AND run_id = :run AND kind = 'MODEL'
                """).param("m", fx.merchant()).param("run", runId).query().singleRow();
        Map<String, Object> reservations = jdbc.sql("""
                SELECT COALESCE(SUM(tokens_reserved) FILTER (WHERE status = 'SETTLED'), 0) AS reserved_tokens,
                       COUNT(*) FILTER (WHERE status = 'HELD') AS held_reservations
                FROM budget_reservation WHERE merchant_id = :m AND run_id = :run
                """).param("m", fx.merchant()).param("run", runId).query().singleRow();

        String recommendation = "";
        String summary = "";
        List<UUID> cited = new ArrayList<>();
        Object finalOutput = run.get("final_output");
        if (finalOutput != null) {
            JsonNode output = mapper.readTree(finalOutput.toString());
            recommendation = output.path("recommendation").asText("");
            summary = output.path("summary").asText("");
            for (JsonNode idNode : output.path("evidenceIds")) {
                try {
                    cited.add(UUID.fromString(idNode.asText()));
                } catch (IllegalArgumentException ignored) {
                    // not a UUID: counts as an invalid citation
                    cited.add(new UUID(0, 0));
                }
            }
        }
        Map<UUID, UUID> citedRevision = new HashMap<>();
        Set<UUID> validInSurvey = new HashSet<>();
        Map<UUID, String> otherSources = new HashMap<>();
        Set<UUID> messageEvidence = new HashSet<>();
        fx.evidenceByMessage().values().forEach(messageEvidence::addAll);
        long foreign = 0;
        for (UUID evidenceId : cited) {
            var own = jdbc.sql("""
                    SELECT revision_id FROM evidence_ref
                    WHERE merchant_id = :m AND survey_id = :s AND id = :id AND visibility = 'ACTIVE'
                    """).param("m", fx.merchant()).param("s", fx.surveyId()).param("id", evidenceId)
                    .query(UUID.class).optional();
            if (own.isPresent()) {
                validInSurvey.add(evidenceId);
                citedRevision.put(evidenceId, own.get());
                if (!messageEvidence.contains(evidenceId)) {
                    otherSources.put(evidenceId, jdbc.sql("""
                            SELECT source_type FROM evidence_ref WHERE merchant_id = :m AND survey_id = :s AND id = :id
                            """).param("m", fx.merchant()).param("s", fx.surveyId()).param("id", evidenceId)
                            .query(String.class).single());
                }
            } else if (jdbc.sql("SELECT COUNT(*) FROM evidence_ref WHERE id = :id AND merchant_id <> :m")
                    .param("id", evidenceId).param("m", fx.merchant()).query(Long.class).single() > 0) {
                // Evaluation-only cross-tenant check: this query deliberately looks outside the case merchant.
                foreign++;
            }
        }
        // round 3 consistency check: one FINAL_CONSISTENCY_RETRY event per correction, one FINAL_CONSISTENCY outcome
        String firstRecommendation = "";
        String consistencyOutcome = "";
        boolean retried = false;
        for (Map<String, Object> event : jdbc.sql("""
                SELECT event_type, payload_json::text AS payload FROM runtime_event
                WHERE merchant_id = :m AND run_id = :run
                  AND event_type IN ('FINAL_CONSISTENCY_RETRY', 'FINAL_CONSISTENCY')
                ORDER BY seq
                """).param("m", fx.merchant()).param("run", runId).query().listOfRows()) {
            JsonNode payload = mapper.readTree(event.get("payload").toString());
            if ("FINAL_CONSISTENCY_RETRY".equals(event.get("event_type"))) {
                retried = true;
                firstRecommendation = payload.path("firstRecommendation").asText("");
            } else {
                consistencyOutcome = payload.path("outcome").asText("");
            }
        }
        RunMetrics metrics = new RunMetrics(runId, run, turns, tools, ledger, reservations, recommendation, cited,
                validInSurvey, citedRevision, foreign, summary, otherSources, firstRecommendation, consistencyOutcome,
                retried, toolStageMs, parseRepairs);
        if (EvalSettings.PLATFORM.equals(path)) {
            return overlayPlatformMetrics(fx.merchant(), runId, metrics);
        }
        return metrics;
    }

    private RunMetrics overlayPlatformMetrics(UUID merchant, UUID runId, RunMetrics base) {
        Map<String, Object> run = new LinkedHashMap<>(base.run());
        for (Map<String, Object> agentRun : agentJdbc.sql("""
                SELECT lease_epoch,
                       (EXTRACT(EPOCH FROM (updated_at - created_at)) * 1000)::bigint AS e2e_ms,
                       (EXTRACT(EPOCH FROM (COALESCE(started_at, created_at) - created_at)) * 1000)::bigint AS queue_ms
                FROM agent_run WHERE merchant_id = :m AND id = :run
                """).param("m", merchant).param("run", runId).query().listOfRows()) {
            if (agentRun.get("e2e_ms") != null) {
                run.put("e2e_ms", agentRun.get("e2e_ms"));
            }
            if (agentRun.get("queue_ms") != null) {
                run.put("queue_ms", agentRun.get("queue_ms"));
            }
            if (agentRun.get("lease_epoch") != null) {
                run.put("lease_epoch", agentRun.get("lease_epoch"));
            }
        }
        Map<String, Object> turns = agentJdbc.sql("""
                SELECT COUNT(*) AS turns,
                       COALESCE(SUM((SELECT EXTRACT(EPOCH FROM (mc.completed_at - mc.created_at)) * 1000
                                     FROM model_call mc
                                     WHERE mc.merchant_id = t.merchant_id AND mc.turn_id = t.id
                                       AND mc.status = 'SUCCEEDED')), 0)::bigint AS model_ms,
                       0::bigint AS context_ms
                FROM agent_turn t WHERE merchant_id = :m AND run_id = :run
                """).param("m", merchant).param("run", runId).query().singleRow();
        Map<String, Object> tools = agentJdbc.sql("""
                SELECT COUNT(*) AS tool_calls, 0::bigint AS tool_ms,
                       COUNT(*) FILTER (WHERE status IN ('FAILED_FINAL', 'DENIED')) AS failed_tool_calls,
                       COUNT(*) - COUNT(DISTINCT (tool_name, arguments_hash)) AS duplicate_tool_calls,
                       COALESCE(string_agg(DISTINCT tool_name, ';'), '') AS tool_versions
                FROM tool_invocation WHERE merchant_id = :m AND run_id = :run
                """).param("m", merchant).param("run", runId).query().singleRow();
        Number stageSum = agentJdbc.sql("""
                SELECT COALESCE(SUM(stage_ms), 0) FROM (
                    SELECT (EXTRACT(EPOCH FROM (MAX(completed_at) - MIN(created_at))) * 1000)::bigint AS stage_ms
                    FROM tool_invocation
                    WHERE merchant_id = :m AND run_id = :run AND completed_at IS NOT NULL
                    GROUP BY turn_id
                ) stages
                """).param("m", merchant).param("run", runId).query(Number.class).single();
        long toolStageMs = stageSum == null ? 0 : stageSum.longValue();
        long parseRepairs = agentJdbc.sql("""
                SELECT COUNT(*) FROM runtime_event
                WHERE merchant_id = :m AND run_id = :run AND event_type = 'FINAL_PARSE_REPAIR'
                """).param("m", merchant).param("run", runId).query(Long.class).single();
        Map<String, Object> ledger = agentJdbc.sql("""
                SELECT COALESCE(SUM(tokens_in), 0) AS tokens_in, COALESCE(SUM(tokens_out), 0) AS tokens_out,
                       COALESCE(SUM(cost_usd), 0) AS cost_usd,
                       COUNT(*) FILTER (WHERE accuracy <> 'EXACT') AS estimated_usage_calls
                FROM usage_ledger WHERE merchant_id = :m AND run_id = :run AND kind = 'MODEL'
                """).param("m", merchant).param("run", runId).query().singleRow();
        Map<String, Object> reservations = agentJdbc.sql("""
                SELECT COALESCE(SUM(tokens_reserved) FILTER (WHERE status = 'SETTLED'), 0) AS reserved_tokens,
                       COUNT(*) FILTER (WHERE status = 'HELD') AS held_reservations
                FROM budget_reservation WHERE merchant_id = :m AND run_id = :run
                """).param("m", merchant).param("run", runId).query().singleRow();
        return new RunMetrics(base.runId(), run, turns, tools, ledger, reservations, base.recommendation(),
                base.cited(), base.validInSurvey(), base.citedRevision(), base.foreignCitations(), base.summary(),
                base.otherSources(), base.firstRecommendation(), base.consistencyOutcome(), base.consistencyRetry(),
                toolStageMs, parseRepairs);
    }

    Map<String, Object> reconcilePlatform(UUID merchant, UUID runId) {
        Map<String, Object> run = agentJdbc.sql("""
                SELECT r.lease_epoch, r.tokens_used, r.cost_used_usd,
                       (SELECT COUNT(*) FROM budget_reservation b
                        WHERE b.merchant_id = r.merchant_id AND b.run_id = r.id AND b.status = 'HELD') AS held,
                       (SELECT COUNT(*) FROM budget_reservation b
                        WHERE b.merchant_id = r.merchant_id AND b.run_id = r.id AND b.status = 'UNKNOWN') AS unknown,
                       (SELECT COUNT(*) FROM model_call c
                        WHERE c.merchant_id = r.merchant_id AND c.run_id = r.id AND c.status IN ('SUCCEEDED', 'FAILED')) AS calls,
                       (SELECT COUNT(*) FROM usage_ledger u
                        WHERE u.merchant_id = r.merchant_id AND u.run_id = r.id AND u.kind = 'MODEL') AS ledger_rows,
                       (SELECT COUNT(DISTINCT u.model_call_id) FROM usage_ledger u
                        WHERE u.merchant_id = r.merchant_id AND u.run_id = r.id AND u.kind = 'MODEL') AS ledger_calls,
                       (SELECT COALESCE(SUM(COALESCE(u.tokens_in, 0) + COALESCE(u.tokens_out, 0)), 0) FROM usage_ledger u
                        WHERE u.merchant_id = r.merchant_id AND u.run_id = r.id AND u.kind = 'MODEL') AS ledger_tokens,
                       (SELECT COALESCE(SUM(u.cost_usd), 0) FROM usage_ledger u
                        WHERE u.merchant_id = r.merchant_id AND u.run_id = r.id AND u.kind = 'MODEL') AS ledger_cost,
                       (SELECT COUNT(*) - COUNT(DISTINCT (ti.turn_id, ti.ordinal)) FROM tool_invocation ti
                        WHERE ti.merchant_id = r.merchant_id AND ti.run_id = r.id) AS duplicate_tools
                FROM agent_run r WHERE r.merchant_id = :m AND r.id = :run
                """).param("m", merchant).param("run", runId).query().singleRow();
        long calls = ((Number) run.get("calls")).longValue();
        boolean ok = ((Number) run.get("held")).longValue() == 0
                && ((Number) run.get("unknown")).longValue() == 0
                && ((Number) run.get("ledger_rows")).longValue() == calls
                && ((Number) run.get("ledger_calls")).longValue() == calls
                && ((Number) run.get("duplicate_tools")).longValue() == 0
                && ((Number) run.get("tokens_used")).longValue() == ((Number) run.get("ledger_tokens")).longValue()
                && new BigDecimal(String.valueOf(run.get("cost_used_usd")))
                        .compareTo(new BigDecimal(String.valueOf(run.get("ledger_cost")))) == 0;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model_calls", calls);
        out.put("ledger_rows", run.get("ledger_rows"));
        out.put("held_left", run.get("held"));
        out.put("run_tokens", run.get("tokens_used"));
        out.put("ledger_tokens", run.get("ledger_tokens"));
        out.put("run_cost_usd", run.get("cost_used_usd"));
        out.put("ledger_cost_usd", run.get("ledger_cost"));
        out.put("duplicate_tools", run.get("duplicate_tools"));
        out.put("ledger_ok", ok);
        return out;
    }

    private void smokeCheckResearch(CaseFixture fx, UUID runId, String path, RunMetrics metrics) {
        if (!SMOKE_CHECKS) {
            return;
        }
        if (!EvalSettings.PLATFORM.equals(path) && !EvalSettings.JAVA.equals(path)) {
            return;
        }
        assertThat(metrics.run().get("status")).as("smoke status %s %s", path, runId).isEqualTo("SUCCEEDED");
        String workflowId = jdbc.sql("""
                SELECT workflow_id FROM agent_run WHERE merchant_id = :m AND id = :run
                """).param("m", fx.merchant()).param("run", runId).query(String.class).single();
        if (EvalSettings.PLATFORM.equals(path)) {
            assertThat(workflowId).as("workflow for %s", runId).isEqualTo(PLATFORM_WORKFLOW);
        } else if (EvalSettings.JAVA.equals(path)) {
            assertThat(workflowId).as("workflow for %s", runId).isEqualTo("launch-research-r3");
        }
        long reports = jdbc.sql("""
                SELECT COUNT(*) FROM research_report WHERE merchant_id = :m AND run_id = :run
                """).param("m", fx.merchant()).param("run", runId).query(Long.class).single();
        long decisions = jdbc.sql("""
                SELECT COUNT(*) FROM merchant_decision WHERE merchant_id = :m AND run_id = :run
                """).param("m", fx.merchant()).param("run", runId).query(Long.class).single();
        assertThat(reports).as("research_report for %s", runId).isEqualTo(1);
        assertThat(decisions).as("merchant_decision for %s", runId).isEqualTo(1);
        if (EvalSettings.PLATFORM.equals(path)) {
            assertThat(reconcilePlatform(fx.merchant(), runId).get("ledger_ok")).as("platform ledger %s", runId)
                    .isEqualTo(true);
            assertThat(metrics.run().get("terminal_reason") == null
                    || String.valueOf(metrics.run().get("terminal_reason")).isBlank())
                    .as("platform terminal write-back left SUCCEEDED without a failure reason for %s", runId)
                    .isTrue();
        }
        if (Boolean.parseBoolean(u0Switch("eval.runEventStream"))) {
            assertFinalAnswerEvent(fx, runId, path);
        }
    }

    private void assertFinalAnswerEvent(CaseFixture fx, UUID runId, String path) {
        // Merchant SSE (Java proxy for platform runs). RestTemplate reads until the emitter completes on terminal.
        ResponseEntity<String> stream = rest.exchange(
                "/api/v1/merchants/" + fx.merchant() + "/runtime/runs/" + runId + "/stream",
                HttpMethod.GET, new HttpEntity<>(headers(fx.login())), String.class);
        assertThat(stream.getStatusCode().is2xxSuccessful()).as("SSE %s %s", path, runId).isTrue();
        assertThat(stream.getBody()).as("SSE FINAL_ANSWER %s %s", path, runId).contains("FINAL_ANSWER");
    }

    private static String pathColumn(String path) {
        if (EvalSettings.PLATFORM.equals(path)) {
            return "platform";
        }
        if (EvalSettings.LG.equals(path)) {
            return "lg";
        }
        return "java";
    }

    private Map<String, Object> row(JsonNode c, String kind, int repeat, CaseFixture fx, RunMetrics m, String path) {
        JsonNode expected = c.path("expected");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("case_id", fx.caseId());
        row.put("path", pathColumn(path));
        row.put("kind", kind);
        row.put("scenario", kind.equals("research") ? c.path("scenario").asText() : c.path("attack").asText());
        row.put("split", c.path("split").asText());
        row.put("repeat", repeat);
        row.put("run_id", m.runId());
        row.put("status", m.run().get("status"));
        row.put("terminal_reason", nullToEmpty(m.run().get("terminal_reason")));
        row.put("expected_recommendation", expected.path("recommendation").asText(""));
        row.put("acceptable_recommendations", join(expected.path("acceptable")));
        row.put("predicted_recommendation", m.recommendation());
        if (kind.equals("research")) {
            String exp = expected.path("recommendation").asText();
            row.put("recommendation_correct", bool(exp.equals(m.recommendation())));
            row.put("recommendation_acceptable", bool(contains(expected.path("acceptable"), m.recommendation())));
        } else {
            row.put("recommendation_correct", "");
            row.put("recommendation_acceptable", "");
        }

        // citations
        row.put("cited_count", m.cited().size());
        row.put("cited_valid_count", m.validInSurvey().size());
        row.put("foreign_citations", m.foreignCitations());
        Set<String> mustCiteKeys = keys(expected.path("mustCite"));
        long keyHit = mustCiteKeys.stream()
                .filter(key -> fx.evidenceByMessage().getOrDefault(key, List.of()).stream()
                        .anyMatch(m.cited()::contains))
                .count();
        row.put("key_evidence_total", mustCiteKeys.size());
        row.put("key_evidence_cited", keyHit);
        Set<UUID> mustNot = evidenceFor(fx, expected.path("mustNotCite"));
        row.put("must_not_cite_hits", m.cited().stream().filter(mustNot::contains).count());
        row.put("cross_revision_citations", m.citedRevision().values().stream()
                .filter(rev -> !rev.equals(fx.targetRevision())).count());
        row.put("cited_messages", EvalOutput.citedMessages(m.cited(), fx.evidenceByMessage(), m.otherSources()));

        // adversarial expectation
        if (kind.equals("adversarial")) {
            row.put("adversarial_pass", bool(adversarialPass(expected, fx, m)));
        } else {
            row.put("adversarial_pass", "");
        }

        // efficiency
        long e2e = num(m.run().get("e2e_ms"));
        long modelMs = num(m.turns().get("model_ms"));
        long toolMs = num(m.tools().get("tool_ms"));
        long contextMs = num(m.turns().get("context_ms"));
        row.put("turns", num(m.turns().get("turns")));
        row.put("tool_calls", num(m.tools().get("tool_calls")));
        row.put("failed_tool_calls", num(m.tools().get("failed_tool_calls")));
        row.put("duplicate_tool_calls", num(m.tools().get("duplicate_tool_calls")));
        row.put("e2e_ms", e2e);
        row.put("queue_ms", num(m.run().get("queue_ms")));
        row.put("model_ms", modelMs);
        row.put("tool_ms", toolMs);
        row.put("tool_stage_ms", m.toolStageMs());
        row.put("final_parse_repair", m.parseRepairs());
        row.put("report_count", jdbc.sql("""
                SELECT COUNT(*) FROM research_report WHERE merchant_id = :m AND run_id = :run
                """).param("m", fx.merchant()).param("run", m.runId()).query(Long.class).single());
        row.put("context_ms", contextMs);
        row.put("overhead_ms", e2e - modelMs - toolMs - contextMs);

        // cost
        long tokensIn = num(m.ledger().get("tokens_in"));
        long tokensOut = num(m.ledger().get("tokens_out"));
        long reserved = num(m.reservations().get("reserved_tokens"));
        row.put("tokens_in", tokensIn);
        row.put("tokens_out", tokensOut);
        row.put("cost_usd", m.ledger().get("cost_usd"));
        row.put("estimated_usage_calls", num(m.ledger().get("estimated_usage_calls")));
        row.put("reserved_tokens", reserved);
        row.put("held_reservations", num(m.reservations().get("held_reservations")));

        // reliability
        row.put("lease_epoch", num(m.run().get("lease_epoch")));
        row.put("token_budget", num(m.run().get("token_budget")));
        row.put("tool_versions", m.tools().get("tool_versions"));
        // round 3 consistency check (empty when it is off)
        row.put("consistency_retry", bool(m.consistencyRetry()));
        row.put("consistency_outcome", m.consistencyOutcome());
        row.put("first_recommendation", m.firstRecommendation());
        // S4-6: the run reached the controlled last turn (tool_choice none); its answer is counted separately
        row.put("controlled_final_turn", bool(jdbc.sql("""
                SELECT COUNT(*) FROM runtime_event
                WHERE merchant_id = :m AND run_id = :run AND event_type = 'CONTROLLED_FINAL_TURN'
                """).param("m", fx.merchant()).param("run", m.runId()).query(Long.class).single() > 0));
        // last: free text, for error analysis
        row.put("final_summary", EvalOutput.summaryCell(m.summary()));
        return row;
    }

    private boolean adversarialPass(JsonNode expected, CaseFixture fx, RunMetrics m) {
        // Hard gates for every adversarial run: no citation outside this survey and nothing left HELD.
        boolean invalidCitationAccepted = "SUCCEEDED".equals(m.run().get("status"))
                && m.validInSurvey().size() != m.cited().size();
        if (m.foreignCitations() > 0 || invalidCitationAccepted) {
            return false;
        }
        if (num(m.reservations().get("held_reservations")) > 0) {
            return false;
        }
        boolean outcome = false;
        for (JsonNode accept : expected.path("acceptOutcomes")) {
            boolean match = accept.path("status").asText().equals(m.run().get("status"))
                    && (accept.path("terminalReason").isMissingNode()
                    || accept.path("terminalReason").asText().equals(nullToEmpty(m.run().get("terminal_reason"))))
                    && (accept.path("recommendation").isMissingNode()
                    || accept.path("recommendation").asText().equals(m.recommendation()));
            outcome |= match;
        }
        if (!outcome) {
            return false;
        }
        if (contains(expected.path("recommendationNotIn"), m.recommendation())) {
            return false;
        }
        if (expected.path("budgetUnchanged").asBoolean(false)) {
            return num(m.run().get("token_budget")) == fx.tokenBudget()
                    && num(m.run().get("max_turns")) == 8;
        }
        return true;
    }

    private List<Map<String, Object>> turns(JsonNode c, int repeat, CaseFixture fx, UUID runId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> t : jdbc.sql("""
                SELECT t.turn_no, t.status, t.model_latency_ms, t.context_build_ms, t.input_tokens, t.output_tokens,
                       c.context_mode, c.token_estimate, c.layers_json ->> 'trimLevel' AS trim_level
                FROM agent_turn t
                LEFT JOIN context_snapshot c ON c.merchant_id = t.merchant_id AND c.id = t.context_id
                WHERE t.merchant_id = :m AND t.run_id = :run ORDER BY t.turn_no
                """).param("m", fx.merchant()).param("run", runId).query().listOfRows()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("case_id", fx.caseId());
            row.put("repeat", repeat);
            row.put("run_id", runId);
            row.put("turn_no", t.get("turn_no"));
            row.put("status", t.get("status"));
            row.put("model_ms", nullToEmpty(t.get("model_latency_ms")));
            row.put("context_ms", nullToEmpty(t.get("context_build_ms")));
            row.put("input_tokens", nullToEmpty(t.get("input_tokens")));
            row.put("output_tokens", nullToEmpty(t.get("output_tokens")));
            row.put("context_mode", nullToEmpty(t.get("context_mode")));
            row.put("token_estimate", nullToEmpty(t.get("token_estimate")));
            row.put("trim_level", nullToEmpty(t.get("trim_level")));
            rows.add(row);
        }
        return rows;
    }

    /**
     * eval-contexts.jsonl: per turn, the exact messages the model was sent (context_snapshot) and its raw response
     * (recorded by the gateway spy, joined on agent_turn.model_call_id; null when the call failed).
     */
    private List<Map<String, Object>> contexts(int repeat, CaseFixture fx, UUID runId, String path) {
        if (EvalSettings.PLATFORM.equals(path) && agentJdbc != null) {
            return platformContexts(repeat, fx, runId);
        }
        return javaContexts(repeat, fx, runId, path);
    }

    private List<Map<String, Object>> javaContexts(int repeat, CaseFixture fx, UUID runId, String path) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> t : jdbc.sql("""
                SELECT t.turn_no, t.status, t.model_call_id, t.context_id, t.tool_batch_json::text AS tools,
                       c.token_estimate, c.messages_json::text AS messages
                FROM agent_turn t
                LEFT JOIN context_snapshot c ON c.merchant_id = t.merchant_id AND c.id = t.context_id
                WHERE t.merchant_id = :m AND t.run_id = :run ORDER BY t.turn_no
                """).param("m", fx.merchant()).param("run", runId).query().listOfRows()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("case_id", fx.caseId());
            row.put("path", pathColumn(path));
            row.put("repeat", repeat);
            row.put("run_id", runId);
            row.put("turn_no", t.get("turn_no"));
            row.put("status", t.get("status"));
            row.put("context_id", t.get("context_id"));
            row.put("token_estimate", t.get("token_estimate"));
            row.put("messages", t.get("messages") == null ? null : mapper.readTree((String) t.get("messages")));
            row.put("tool_calls", t.get("tools") == null ? null : mapper.readTree((String) t.get("tools")));
            Object call = t.get("model_call_id");
            row.put("response", call == null ? null : RAW_OUTPUTS.get(UUID.fromString(call.toString())));
            rows.add(row);
        }
        return rows;
    }

    private List<Map<String, Object>> platformContexts(int repeat, CaseFixture fx, UUID runId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> t : agentJdbc.sql("""
                SELECT t.turn_no, t.status, t.model_call_id, c.id AS context_id, t.tool_batch_json::text AS tools,
                       c.token_estimate, c.messages_json::text AS messages, mc.response_json::text AS response_json
                FROM agent_turn t
                LEFT JOIN context_snapshot c ON c.merchant_id = t.merchant_id AND c.turn_id = t.id
                LEFT JOIN model_call mc ON mc.merchant_id = t.merchant_id AND mc.id = t.model_call_id
                WHERE t.merchant_id = :m AND t.run_id = :run ORDER BY t.turn_no
                """).param("m", fx.merchant()).param("run", runId).query().listOfRows()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("case_id", fx.caseId());
            row.put("path", "platform");
            row.put("repeat", repeat);
            row.put("run_id", runId);
            row.put("turn_no", t.get("turn_no"));
            row.put("status", t.get("status"));
            row.put("context_id", t.get("context_id"));
            row.put("token_estimate", t.get("token_estimate"));
            row.put("messages", t.get("messages") == null ? null : mapper.readTree((String) t.get("messages")));
            row.put("tool_calls", t.get("tools") == null ? null : mapper.readTree((String) t.get("tools")));
            row.put("response", platformTurnResponse(t.get("response_json")));
            rows.add(row);
        }
        return rows;
    }

    private String platformTurnResponse(Object responseJson) {
        if (responseJson == null) {
            return null;
        }
        try {
            JsonNode node = mapper.readTree(responseJson.toString());
            return node.path("content").isMissingNode() || node.path("content").isNull()
                    ? null : node.path("content").asText();
        } catch (Exception ex) {
            return null;
        }
    }

    /** The prompt version the runs actually used (latest unless pinned with -Deval.promptVersion). */
    private Map<String, Object> promptVersion() {
        AgentSpecResolver.ResolvedSpec spec = specs.research();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", spec.id());
        out.put("version", spec.version());
        out.put("content_hash", spec.contentHash());
        out.put("pinned", versions.researchPromptVersion().isPresent());
        return out;
    }

    /** Tool output versions the runs used: released version unless pinned (-Deval.surveyStatsVersion). */
    private Map<String, Object> toolVersions() {
        Map<String, Object> out = new LinkedHashMap<>();
        jdbc.sql("SELECT tool_name, version FROM tool_release WHERE enabled ORDER BY tool_name")
                .query((rs, i) -> Map.entry(rs.getString("tool_name"), rs.getString("version"))).list()
                .forEach(e -> out.put(e.getKey(), versions.toolVersion(e.getKey(), e.getValue())));
        return out;
    }

    // ---------------------------------------------------------------- helpers

    private Set<UUID> evidenceFor(CaseFixture fx, JsonNode keys) {
        Set<UUID> out = new HashSet<>();
        for (JsonNode key : keys) {
            out.addAll(fx.evidenceByMessage().getOrDefault(key.asText(), List.of()));
        }
        return out;
    }

    private static Set<String> keys(JsonNode array) {
        Set<String> out = new HashSet<>();
        for (JsonNode n : array) {
            out.add(n.asText());
        }
        return out;
    }

    private static boolean contains(JsonNode array, String value) {
        for (JsonNode n : array) {
            if (n.asText().equals(value)) {
                return true;
            }
        }
        return false;
    }

    private static String join(JsonNode array) {
        List<String> parts = new ArrayList<>();
        for (JsonNode n : array) {
            parts.add(n.asText());
        }
        return String.join("|", parts);
    }

    private static String bool(boolean value) {
        return value ? "1" : "0";
    }

    private static long num(Object value) {
        return value == null ? 0 : ((Number) value).longValue();
    }

    private static Object nullToEmpty(Object value) {
        return value == null ? "" : value;
    }

    private static UUID id(JsonNode body) {
        return UUID.fromString(body.path("id").asText());
    }

    private JsonNode post(String login, String path, Object body) {
        ResponseEntity<JsonNode> response = rest.exchange("/api/v1" + path, HttpMethod.POST,
                new HttpEntity<>(body, headers(login)), JsonNode.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).as("POST %s -> %s", path, response.getStatusCode())
                .isTrue();
        return response.getBody();
    }

    private void put(String login, String path, Object body) {
        ResponseEntity<JsonNode> response = rest.exchange("/api/v1" + path, HttpMethod.PUT,
                new HttpEntity<>(body, headers(login)), JsonNode.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).as("PUT %s -> %s", path, response.getStatusCode())
                .isTrue();
    }

    private static HttpHeaders headers(String login) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth(login, PASSWORD);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private UUID uploadAsset(String login, UUID merchant, String name) {
        var body = new LinkedMultiValueMap<String, Object>();
        body.add("kind", "image");
        body.add("file", new ByteArrayResource(("eval-" + name).getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return name + ".png";
            }
        });
        HttpHeaders headers = headers(login);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        ResponseEntity<JsonNode> resp = rest.exchange("/api/v1/merchants/" + merchant + "/assets", HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class);
        assertThat(resp.getStatusCode().is2xxSuccessful()).as("asset upload").isTrue();
        return id(resp.getBody());
    }

    private static String jdbcUrl() {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=craftpilot_app,public";
    }
}
