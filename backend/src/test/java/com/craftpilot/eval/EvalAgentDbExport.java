package com.craftpilot.eval;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Dumps Agent DB tables for U4 eval debugging before the testcontainer is torn down.
 * Default on-disk form is {@code <table>.json.gz} plus {@code _tables.txt} ({@code name\trowCount} per line).
 */
final class EvalAgentDbExport {
    static final List<String> TABLES = List.of(
            "agent_run", "agent_turn", "tool_invocation", "model_call", "usage_ledger",
            "budget_reservation", "runtime_event", "context_snapshot");

    private EvalAgentDbExport() {}

    static void export(Path outDir, JdbcClient agentJdbc, ObjectMapper mapper) throws IOException {
        Path dir = outDir.resolve("agent-db");
        Files.createDirectories(dir);
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String table : TABLES) {
            List<Map<String, Object>> rows = agentJdbc.sql("SELECT * FROM " + table + " ORDER BY created_at")
                    .query().listOfRows();
            writeTableGzip(dir, mapper, table, rows);
            counts.put(table, rows.size());
        }
        writeManifest(dir, counts);
        verify(dir, mapper);
    }

    /** Writes {@code table.json.gz} as a JSON array (pretty-printed). */
    static void writeTableGzip(Path dir, ObjectMapper mapper, String table, List<Map<String, Object>> rows)
            throws IOException {
        Path file = dir.resolve(table + ".json.gz");
        try (OutputStream raw = Files.newOutputStream(file);
                GZIPOutputStream gzip = new GZIPOutputStream(raw)) {
            mapper.writerWithDefaultPrettyPrinter().writeValue(gzip, rows);
        }
    }

    /** Manifest lines: {@code tableName\trowCount}. */
    static void writeManifest(Path dir, Map<String, Integer> counts) throws IOException {
        StringBuilder body = new StringBuilder();
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            body.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        }
        Files.writeString(dir.resolve("_tables.txt"), body.toString(), StandardCharsets.UTF_8);
    }

    /**
     * Checks every {@code _tables.txt} entry against the JSON array length inside {@code <table>.json.gz}.
     * Rejects leftover plain {@code .json} files and missing gz files.
     */
    static void verify(Path dir, ObjectMapper mapper) throws IOException {
        Path manifest = dir.resolve("_tables.txt");
        if (!Files.isRegularFile(manifest)) {
            throw new IOException("agent-db missing _tables.txt: " + dir);
        }
        List<String> expectedTables = new ArrayList<>();
        for (String line : Files.readAllLines(manifest, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split("\\t");
            if (parts.length != 2) {
                throw new IOException("_tables.txt line must be name\\tcount: " + line);
            }
            String table = parts[0].trim();
            int expected;
            try {
                expected = Integer.parseInt(parts[1].trim());
            } catch (NumberFormatException ex) {
                throw new IOException("_tables.txt count is not an integer: " + line, ex);
            }
            expectedTables.add(table);
            Path gz = dir.resolve(table + ".json.gz");
            Path plain = dir.resolve(table + ".json");
            if (Files.exists(plain)) {
                throw new IOException("agent-db must not keep plain JSON: " + plain);
            }
            if (!Files.isRegularFile(gz)) {
                throw new IOException("agent-db missing " + gz.getFileName());
            }
            int actual = readArrayLength(gz, mapper);
            if (actual != expected) {
                throw new IOException(table + " row count mismatch: gz=" + actual + " manifest=" + expected);
            }
        }
        try (var stream = Files.list(dir)) {
            for (Path p : stream.toList()) {
                String name = p.getFileName().toString();
                if (name.equals("_tables.txt")) {
                    continue;
                }
                if (!name.endsWith(".json.gz")) {
                    throw new IOException("unexpected agent-db file (want *.json.gz only): " + name);
                }
                String table = name.substring(0, name.length() - ".json.gz".length());
                if (!expectedTables.contains(table)) {
                    throw new IOException("gz file not listed in _tables.txt: " + name);
                }
            }
        }
    }

    static int readArrayLength(Path gzipJson, ObjectMapper mapper) throws IOException {
        try (InputStream raw = Files.newInputStream(gzipJson);
                GZIPInputStream gzip = new GZIPInputStream(raw)) {
            JsonNode node = mapper.readTree(gzip);
            if (node == null || !node.isArray()) {
                throw new IOException("expected JSON array in " + gzipJson);
            }
            return node.size();
        }
    }
}
