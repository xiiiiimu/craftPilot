package com.craftpilot.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class EvalAgentDbExportTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tmp;

    @Test
    void gzipExportMatchesManifestRowCounts() throws Exception {
        Path dir = tmp.resolve("agent-db");
        Files.createDirectories(dir);
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<Map<String, Object>> runs = List.of(
                Map.of("id", "run-1"), Map.of("id", "run-2"), Map.of("id", "run-3"));
        List<Map<String, Object>> turns = List.of(Map.of("id", "only"));
        EvalAgentDbExport.writeTableGzip(dir, MAPPER, "agent_run", runs);
        EvalAgentDbExport.writeTableGzip(dir, MAPPER, "agent_turn", turns);
        counts.put("agent_run", runs.size());
        counts.put("agent_turn", turns.size());
        EvalAgentDbExport.writeManifest(dir, counts);

        EvalAgentDbExport.verify(dir, MAPPER);

        assertThat(dir.resolve("agent_run.json.gz")).exists();
        assertThat(dir.resolve("agent_turn.json.gz")).exists();
        assertThat(dir.resolve("agent_run.json")).doesNotExist();
        assertThat(Files.readString(dir.resolve("_tables.txt"))).isEqualTo("agent_run\t3\nagent_turn\t1\n");
        assertThat(EvalAgentDbExport.readArrayLength(dir.resolve("agent_run.json.gz"), MAPPER)).isEqualTo(3);
    }

    @Test
    void verifyFailsWhenManifestCountDoesNotMatchGzip() throws Exception {
        Path dir = tmp.resolve("agent-db");
        Files.createDirectories(dir);
        EvalAgentDbExport.writeTableGzip(dir, MAPPER, "agent_run", List.of(Map.of("id", "a")));
        EvalAgentDbExport.writeManifest(dir, Map.of("agent_run", 99));

        assertThatThrownBy(() -> EvalAgentDbExport.verify(dir, MAPPER))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("row count mismatch");
    }
}
