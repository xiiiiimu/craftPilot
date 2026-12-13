package com.craftpilot.eval;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

/** Dumps Agent DB tables for U4 eval debugging before the testcontainer is torn down. */
final class EvalAgentDbExport {
    private static final List<String> TABLES = List.of(
            "agent_run", "agent_turn", "tool_invocation", "model_call", "usage_ledger",
            "budget_reservation", "runtime_event", "context_snapshot");

    private EvalAgentDbExport() {}

    static void export(Path outDir, JdbcClient agentJdbc, ObjectMapper mapper) throws IOException {
        Path dir = outDir.resolve("agent-db");
        Files.createDirectories(dir);
        for (String table : TABLES) {
            List<Map<String, Object>> rows = agentJdbc.sql("SELECT * FROM " + table + " ORDER BY created_at")
                    .query().listOfRows();
            mapper.writerWithDefaultPrettyPrinter()
                    .writeValue(dir.resolve(table + ".json"), rows);
        }
        Files.writeString(dir.resolve("_tables.txt"), String.join("\n", TABLES) + "\n", StandardCharsets.UTF_8);
    }
}