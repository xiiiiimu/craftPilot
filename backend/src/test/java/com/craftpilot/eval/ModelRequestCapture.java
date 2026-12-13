package com.craftpilot.eval;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

/** Dumps chat completion request bodies when {@code -Deval.captureModelRequests=true}. */
final class ModelRequestCapture {
    private static final AtomicReference<Path> dir = new AtomicReference<>();
    private static final ThreadLocal<String> side = new ThreadLocal<>();
    private static final ThreadLocal<String> scenario = new ThreadLocal<>();

    private ModelRequestCapture() {}

    static boolean enabled() {
        return Boolean.getBoolean("eval.captureModelRequests");
    }

    static void configure(Path outputDir) throws IOException {
        Files.createDirectories(outputDir);
        dir.set(outputDir);
    }

    static void setSide(String path) {
        side.set(path);
    }

    static void setScenario(String name) {
        scenario.set(name);
    }

    static void clearThreadState() {
        side.remove();
        scenario.remove();
    }

    static void recordStubBody(String requestJson) {
        String path = side.get();
        if (path == null) {
            path = "java";
        }
        record(path, requestJson);
    }

    static void record(String pathLabel, String requestJson) {
        Path root = dir.get();
        if (root == null) {
            return;
        }
        String name = scenario.get();
        if (name == null || name.isBlank()) {
            name = "capture";
        }
        Path file = root.resolve(name + "-" + pathLabel + ".json");
        try {
            Files.writeString(file, requestJson, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("cannot write " + file, ex);
        }
    }
}