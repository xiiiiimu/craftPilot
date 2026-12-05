package com.craftpilot.eval;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The LangGraph worker ({@code agent-py/}) as a child process of the evaluation run ({@code eval.path=lg}). It claims
 * the lg runs through the management port of the application under test, exactly as in a deployment. The worker
 * secret goes through the environment, never the command line; the worker's own log (which never contains the secret
 * or run tokens) is written next to the evaluation output.
 *
 * <p>Python: {@code eval.python} if set, else {@code agent-py/.venv} if it exists, else {@code python} on the PATH.
 */
final class LgWorkerProcess implements AutoCloseable {
    private final Process process;

    private LgWorkerProcess(Process process) {
        this.process = process;
    }

    static LgWorkerProcess start(String baseUrl, String secret, Path log) throws IOException {
        return start(baseUrl, secret, "lg-eval", log);
    }

    static LgWorkerProcess start(String baseUrl, String secret, String workerId, Path log) throws IOException {
        Path agentDir = Path.of("..", "agent-py").toAbsolutePath().normalize();
        if (!Files.isDirectory(agentDir.resolve("craftpilot_agent"))) {
            throw new IllegalStateException("eval.path=lg needs the worker in " + agentDir);
        }
        ProcessBuilder builder = new ProcessBuilder(List.of(python(agentDir), "-m", "craftpilot_agent",
                "--worker-id", workerId, "--poll-seconds", "0.1"))
                .directory(agentDir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        builder.environment().put("CRAFTPILOT_INTERNAL_BASE_URL", baseUrl);
        builder.environment().put("CRAFTPILOT_INTERNAL_WORKER_SECRET", secret);
        builder.environment().put("PYTHONUNBUFFERED", "1");
        Process process = builder.start();
        if (!process.isAlive()) {
            throw new IllegalStateException("LangGraph worker exited at start (exit " + process.exitValue()
                    + "), see " + log);
        }
        return new LgWorkerProcess(process);
    }

    boolean alive() {
        return process.isAlive();
    }

    /**
     * Fault injection: ends the worker the way a crash does (no shutdown hook, no abandon), together with any child
     * process (the Windows venv launcher starts the real interpreter as a child).
     */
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

    private static String python(Path agentDir) {
        String configured = System.getProperty("eval.python", "");
        if (!configured.isBlank()) {
            return configured;
        }
        for (Path candidate : List.of(agentDir.resolve(".venv/Scripts/python.exe"), agentDir.resolve(".venv/bin/python"))) {
            if (Files.isExecutable(candidate)) {
                return candidate.toString();
            }
        }
        return "python";
    }
}
