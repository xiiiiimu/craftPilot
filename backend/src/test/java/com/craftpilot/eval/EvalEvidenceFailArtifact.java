package com.craftpilot.eval;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Writes {@code outDir/artifacts/{caseId}-r{repeat}-{path}-evidence-fail.json} when a run fails evidence validation. */
final class EvalEvidenceFailArtifact {
    private EvalEvidenceFailArtifact() {}

    static void writeIfNeeded(Path outDir, String caseId, int repeat, String path, UUID merchantId, UUID runId,
                              JdbcClient businessJdbc, JdbcClient agentJdbc, ObjectMapper mapper) throws IOException {
        Path artifacts = outDir.resolve("artifacts");
        Files.createDirectories(artifacts);
        String fileName = "%s-r%d-%s-evidence-fail.json".formatted(caseId, repeat, pathLabel(path));
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("caseId", caseId);
        doc.put("repeat", repeat);
        doc.put("path", pathLabel(path));
        doc.put("runId", runId.toString());
        doc.put("merchantId", merchantId.toString());
        Map<String, Object> payload = loadPayload(merchantId, runId, path, businessJdbc, agentJdbc, mapper)
                .orElseGet(() -> fallbackPayload(merchantId, runId, path, businessJdbc, agentJdbc));
        doc.putAll(payload);
        mapper.writerWithDefaultPrettyPrinter().writeValue(artifacts.resolve(fileName), doc);
    }

    private static String pathLabel(String path) {
        if (EvalSettings.PLATFORM.equals(path)) {
            return "platform";
        }
        if (EvalSettings.LG.equals(path)) {
            return "lg";
        }
        return "java";
    }

    private static Optional<Map<String, Object>> loadPayload(UUID merchantId, UUID runId, String path,
                                                               JdbcClient businessJdbc, JdbcClient agentJdbc,
                                                               ObjectMapper mapper) {
        JdbcClient primary = EvalSettings.PLATFORM.equals(path) ? agentJdbc : businessJdbc;
        if (primary == null) {
            return Optional.empty();
        }
        Optional<String> payloadJson = primary.sql("""
                        SELECT payload_json::text FROM runtime_event
                        WHERE merchant_id = :m AND run_id = :run AND event_type = 'EVIDENCE_VALIDATION_FAILED'
                        ORDER BY seq DESC LIMIT 1
                        """).param("m", merchantId).param("run", runId).query(String.class).optional();
        if (payloadJson.isEmpty()) {
            return Optional.empty();
        }
        try {
            JsonNode node = mapper.readTree(payloadJson.get());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("claimed", jsonStringList(node.path("claimed")));
            out.put("invalidIds", jsonStringList(node.path("invalidIds")));
            out.put("malformed", node.path("malformed").asBoolean(false));
            if (node.hasNonNull("finalAnswer")) {
                out.put("finalAnswer", node.path("finalAnswer").isTextual()
                        ? node.path("finalAnswer").asText() : node.path("finalAnswer").toString());
            }
            return Optional.of(out);
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    private static Map<String, Object> fallbackPayload(UUID merchantId, UUID runId, String path,
                                                       JdbcClient businessJdbc, JdbcClient agentJdbc) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("claimed", List.of());
        out.put("invalidIds", List.of());
        out.put("malformed", false);
        JdbcClient turns = EvalSettings.PLATFORM.equals(path) && agentJdbc != null ? agentJdbc : businessJdbc;
        out.put("finalAnswer", turns.sql("""
                        SELECT response_content FROM agent_turn
                        WHERE merchant_id = :m AND run_id = :run AND status = 'RESPONSE_COMMITTED'
                        ORDER BY turn_no DESC LIMIT 1
                        """).param("m", merchantId).param("run", runId).query(String.class).optional().orElse(""));
        return out;
    }

    private static List<String> jsonStringList(JsonNode array) {
        if (!array.isArray()) {
            return List.of();
        }
        List<String> out = new java.util.ArrayList<>();
        for (JsonNode item : array) {
            out.add(item.asText());
        }
        return out;
    }
}