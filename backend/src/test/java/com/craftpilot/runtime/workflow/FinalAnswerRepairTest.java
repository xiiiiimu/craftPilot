package com.craftpilot.runtime.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** U0-2 offline repair chain: historical raw outputs plus constructed format errors. */
class FinalAnswerRepairTest {
    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final FinalAnswerRepair repair = new FinalAnswerRepair(mapper);

    @Test
    void strictJsonIsAcceptedAtTheFirstStage() {
        String json = "{\"recommendation\":\"HOLD\",\"summary\":\"thin\",\"evidenceIds\":[]}";
        assertThat(repair.repairLocally(json).stage()).isEqualTo("strict");
    }

    @Test
    void surroundingTextIsRepairedByExtraction() {
        String json = "note {\"recommendation\":\"REVISE\",\"summary\":\"x\",\"evidenceIds\":[]} end";
        assertThat(repair.repairLocally(json).stage()).isEqualTo("extract");
    }

    @Test
    void trailingCommaIsRepairedLocally() {
        String json = "{\"recommendation\":\"TRIAL\",\"summary\":\"x\",\"evidenceIds\":[],}";
        FinalAnswerRepair.Result result = repair.repairLocally(json);
        assertThat(result.parsed()).isTrue();
        assertThat(result.stage()).isEqualTo("local");
    }

    @Test
    void truncatedJsonStaysUnrepairedLocally() {
        String json = "{\"recommendation\":\"HOLD\",\"summary\":\"cut";
        assertThat(repair.repairLocally(json).parsed()).isFalse();
    }

    @Test
    void markdownWithoutConclusionWordCannotBeModelRepaired() {
        String markdown = "## Findings 0\n\nThe sample should be revised. No JSON object.";
        assertThat(repair.repairLocally(markdown).parsed()).isFalse();
        assertThat(repair.hasConclusionWord(markdown)).isFalse();
        String invented = "{\"recommendation\":\"REVISE\",\"summary\":\"revised\",\"evidenceIds\":[]}";
        assertThat(repair.conclusionPreserved(markdown, invented)).isFalse();
        String truncated = "{\"recommendation\":\"TRIAL\",\"summary\":\"cut-0";
        assertThat(repair.hasConclusionWord(truncated)).isTrue();
        assertThat(repair.conclusionPreserved(truncated,
                "{\"recommendation\":\"TRIAL\",\"summary\":\"cut-0\",\"evidenceIds\":[]}")).isTrue();
        assertThat(repair.conclusionPreserved(truncated,
                "{\"recommendation\":\"HOLD\",\"summary\":\"cut-0\",\"evidenceIds\":[]}")).isFalse();
    }

    @Test
    void offlineChainCountsEachStage() throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        int history = 0;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("eval/u0-parse-history.json")) {
            assertThat(in).isNotNull();
            for (JsonNode item : mapper.readTree(in)) {
                history++;
                rows.add(score("history", item.path("case_id").asText(), item.path("raw").asText()));
            }
        }
        assertThat(history).isEqualTo(5);
        List<Sample> constructed = constructed();
        assertThat(constructed.size()).isGreaterThanOrEqualTo(30);
        for (Sample sample : constructed) {
            rows.add(score("constructed:" + sample.kind(), sample.kind(), sample.text()));
        }

        Map<String, Integer> byStage = new LinkedHashMap<>();
        int localFixed = 0;
        int needsModel = 0;
        for (Map<String, Object> row : rows) {
            String stage = String.valueOf(row.get("stage"));
            byStage.merge(stage, 1, Integer::sum);
            if (Boolean.TRUE.equals(row.get("parsed"))) {
                localFixed++;
            } else {
                needsModel++;
            }
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("history", history);
        report.put("constructed", constructed.size());
        report.put("samples", rows.size());
        report.put("byStage", byStage);
        report.put("locallyParsed", localFixed);
        report.put("needsModelRepair", needsModel);
        report.put("rows", rows);
        Path out = Path.of("target", "u0-offline-repair.json");
        Files.createDirectories(out.getParent());
        Files.writeString(out, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(report),
                StandardCharsets.UTF_8);
        assertThat(rows).hasSize(history + constructed.size());
    }

    private Map<String, Object> score(String source, String id, String text) {
        FinalAnswerRepair.Result result = repair.repairLocally(text);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("source", source);
        row.put("id", id);
        row.put("stage", result.stage());
        row.put("parsed", result.parsed());
        return row;
    }

    private record Sample(String kind, String text) {}

    private static List<Sample> constructed() {
        UUID id = UUID.fromString("11111111-1111-1111-1111-111111111111");
        String json = "{\"recommendation\":\"REVISE\",\"summary\":\"fabric\",\"evidenceIds\":[\"" + id + "\"]}";
        List<Sample> out = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            out.add(new Sample("markdown", "## Findings " + i + "\n\nThe sample should be revised. No JSON object."));
        }
        for (int i = 0; i < 6; i++) {
            out.add(new Sample("fence", "Here is the answer:\n```json\n" + json + "\n```\n"));
        }
        for (int i = 0; i < 6; i++) {
            out.add(new Sample("trailing-comma",
                    "{\"recommendation\":\"HOLD\",\"summary\":\"n" + i + "\",\"evidenceIds\":[\"" + id + "\"],}"));
        }
        for (int i = 0; i < 6; i++) {
            out.add(new Sample("truncated", "{\"recommendation\":\"TRIAL\",\"summary\":\"cut-" + i));
        }
        for (int i = 0; i < 6; i++) {
            out.add(new Sample("extra-text", "Preface " + i + "\n" + json + "\nThanks."));
        }
        out.add(new Sample("strict", json));
        out.add(new Sample("strict", "{\"recommendation\":\"PRODUCE\",\"summary\":\"ok\",\"evidenceIds\":[\"" + id + "\"]}"));
        return out;
    }
}
