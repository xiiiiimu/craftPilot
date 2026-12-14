package com.craftpilot.eval;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The agent platform ({@code agent-platform/}) as a child process for {@code eval.path=platform} or {@code compare}.
 * Alembic migrations run before the HTTP server starts; health is polled on {@code GET /health}.
 *
 * <p>Python: {@code eval.python} if set, else {@code agent-platform/.venv} if it exists, else {@code python} on the PATH.
 */
final class AgentPlatformProcess implements AutoCloseable {
    private final Process process;
    private final String baseUrl;
    private final int port;

    private AgentPlatformProcess(Process process, String host, int port) {
        this.process = process;
        this.port = port;
        this.baseUrl = "http://" + host + ":" + port;
    }

  static AgentPlatformProcess start(String businessBaseUrl, String workerSecret, String runTokenKey, String apiSecret,
                                      String agentDatabaseUrl, String chatBaseUrl, String chatApiKey, String chatModel,
                                      String expectedPromptHash, String expectedToolsHash, String host, int port, Path log,
                                      boolean finalParseRepair, boolean parallelReadonlyTools, boolean researchMemory,
                                      boolean publishResearchReport) throws IOException, InterruptedException {
        return start(businessBaseUrl, workerSecret, runTokenKey, apiSecret, agentDatabaseUrl, chatBaseUrl, chatApiKey,
                chatModel, expectedPromptHash, expectedToolsHash, host, port, log, finalParseRepair,
                parallelReadonlyTools, researchMemory, publishResearchReport, false, false);
    }

  static AgentPlatformProcess start(String businessBaseUrl, String workerSecret, String runTokenKey, String apiSecret,
                                      String agentDatabaseUrl, String chatBaseUrl, String chatApiKey, String chatModel,
                                      String expectedPromptHash, String expectedToolsHash, String host, int port, Path log,
                                      boolean finalParseRepair, boolean parallelReadonlyTools, boolean researchMemory,
                                      boolean publishResearchReport, boolean followupEnabled, boolean delegationEnabled)
            throws IOException, InterruptedException {
        return start(businessBaseUrl, workerSecret, runTokenKey, apiSecret, agentDatabaseUrl, chatBaseUrl, chatApiKey,
                chatModel, expectedPromptHash, expectedToolsHash, host, port, log, finalParseRepair,
                parallelReadonlyTools, researchMemory, publishResearchReport, followupEnabled, delegationEnabled,
                false, false, false);
    }

  static AgentPlatformProcess start(String businessBaseUrl, String workerSecret, String runTokenKey, String apiSecret,
                                      String agentDatabaseUrl, String chatBaseUrl, String chatApiKey, String chatModel,
                                      String expectedPromptHash, String expectedToolsHash, String host, int port, Path log,
                                      boolean finalParseRepair, boolean parallelReadonlyTools, boolean researchMemory,
                                      boolean publishResearchReport, boolean followupEnabled, boolean delegationEnabled,
                                      boolean citationSelfCheck, boolean explicitPlan, boolean multiAgentRetrieve)
            throws IOException, InterruptedException {
        Path platformDir = Path.of("..", "agent-platform").toAbsolutePath().normalize();
        if (!Files.isDirectory(platformDir.resolve("craftpilot_platform"))) {
            throw new IllegalStateException("eval.path=platform needs agent-platform in " + platformDir);
        }
        String python = python(platformDir);
        runAlembic(python, platformDir, agentDatabaseUrl, log);
        ProcessBuilder builder = new ProcessBuilder(List.of(python, "-m", "craftpilot_platform"))
                .directory(platformDir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        Map<String, String> env = builder.environment();
        env.put("CRAFTPILOT_AGENT_DATABASE_URL", agentDatabaseUrl);
        env.put("CRAFTPILOT_AGENT_API_SECRET", apiSecret);
        env.put("CRAFTPILOT_INTERNAL_WORKER_SECRET", workerSecret);
        env.put("CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY", runTokenKey);
        env.put("CRAFTPILOT_BUSINESS_BASE_URL", businessBaseUrl);
        env.put("CRAFTPILOT_CHAT_BASE_URL", chatBaseUrl);
        env.put("CRAFTPILOT_CHAT_API_KEY", chatApiKey);
        env.put("CRAFTPILOT_CHAT_MODEL", chatModel);
        env.put("CRAFTPILOT_AGENT_HOST", host);
        env.put("CRAFTPILOT_AGENT_PORT", String.valueOf(port));
        env.put("CRAFTPILOT_AGENT_EXPECTED_PROMPT_HASH", expectedPromptHash);
        env.put("CRAFTPILOT_AGENT_EXPECTED_TOOLS_HASH", expectedToolsHash == null ? "" : expectedToolsHash);
        env.put("CRAFTPILOT_AGENT_FINAL_PARSE_REPAIR", bool(finalParseRepair));
        env.put("CRAFTPILOT_AGENT_PARALLEL_READONLY_TOOLS", bool(parallelReadonlyTools));
        env.put("CRAFTPILOT_AGENT_RESEARCH_MEMORY", bool(researchMemory));
        env.put("CRAFTPILOT_AGENT_PUBLISH_RESEARCH_REPORT", bool(publishResearchReport));
        env.put("CRAFTPILOT_AGENT_FOLLOWUP_ENABLED", bool(followupEnabled));
        env.put("CRAFTPILOT_AGENT_DELEGATION_ENABLED", bool(delegationEnabled));
        env.put("CRAFTPILOT_AGENT_CITATION_SELF_CHECK_ENABLED", bool(citationSelfCheck));
        env.put("CRAFTPILOT_AGENT_EXPLICIT_PLAN_ENABLED", bool(explicitPlan));
        env.put("CRAFTPILOT_AGENT_MULTI_AGENT_RETRIEVE_ENABLED", bool(multiAgentRetrieve));
        env.put("PYTHONUNBUFFERED", "1");
        Process process = builder.start();
        if (!process.isAlive()) {
            throw new IllegalStateException("agent platform exited at start (exit " + process.exitValue() + "), see " + log);
        }
        waitForHealth(baseUrl(host, port) + "/health", log, process);
        return new AgentPlatformProcess(process, host, port);
    }

    String baseUrl() {
        return baseUrl;
    }

    int port() {
        return port;
    }

    boolean alive() {
        return process.isAlive();
    }

    void kill() {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            process.waitFor(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        process.descendants().forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private static void runAlembic(String python, Path platformDir, String databaseUrl, Path log)
            throws IOException, InterruptedException {
        ProcessBuilder migration = new ProcessBuilder(
                List.of(python, "-m", "alembic", "-x", "url=" + databaseUrl, "upgrade", "head"))
                .directory(platformDir.toFile())
                .redirectErrorStream(true);
        Path migrationLog = log.resolveSibling(log.getFileName() + ".alembic");
        migration.redirectOutput(migrationLog.toFile());
        Map<String, String> env = migration.environment();
        env.put("CRAFTPILOT_AGENT_DATABASE_URL", databaseUrl);
        env.put("PYTHONUNBUFFERED", "1");
        Process process = migration.start();
        if (!process.waitFor(5, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new IllegalStateException("alembic upgrade timed out, see " + migrationLog);
        }
        if (process.exitValue() != 0) {
            String tail = Files.exists(migrationLog) ? Files.readString(migrationLog) : "";
            throw new IllegalStateException("alembic upgrade failed (exit " + process.exitValue() + "): " + tail);
        }
    }

    private static void waitForHealth(String url, Path log, Process process) throws InterruptedException {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive()) {
                throw new IllegalStateException("agent platform exited during startup (exit " + process.exitValue()
                        + "), see " + log);
            }
            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(url)).GET().timeout(Duration.ofSeconds(2)).build(),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    return;
                }
            } catch (IOException | InterruptedException ex) {
                if (ex instanceof InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw interrupted;
                }
            }
            Thread.sleep(200);
        }
        String tail = "";
        try {
            tail = Files.exists(log) ? Files.readString(log) : "";
        } catch (IOException ex) {
            tail = "(cannot read log: " + ex.getMessage() + ")";
        }
        throw new IllegalStateException("agent platform health check timed out at " + url + ", log:\n" + tail);
    }

    private static String baseUrl(String host, int port) {
        return "http://" + host + ":" + port;
    }

    private static String bool(boolean value) {
        return value ? "true" : "false";
    }

    private static String python(Path platformDir) {
        String configured = System.getProperty("eval.python", "");
        if (!configured.isBlank()) {
            return configured;
        }
        for (Path candidate : List.of(platformDir.resolve(".venv/Scripts/python.exe"),
                platformDir.resolve(".venv/bin/python"))) {
            if (Files.isExecutable(candidate)) {
                return candidate.toString();
            }
        }
        return "python";
    }
}