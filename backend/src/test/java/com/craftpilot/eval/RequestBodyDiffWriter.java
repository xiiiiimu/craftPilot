package com.craftpilot.eval;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Builds a field-by-field table from captured Java vs platform chat completion JSON bodies. */
final class RequestBodyDiffWriter {
    private static final List<String> COMPARE_FIELDS = List.of(
            "model", "temperature", "top_p", "seed", "tool_choice", "parallel_tool_calls",
            "max_tokens", "response_format", "tools", "messages");

    private final ObjectMapper mapper = JsonMapper.builder().build();

    void write(Path captureDir, Path markdown, List<String> scenarios) throws Exception {
        StringBuilder md = new StringBuilder();
        md.append("# U4 step 0: chat completion request body diff (C01 scenarios, stub)\n\n");
        md.append("Captured under `").append(captureDir.toString().replace('\\', '/'))
                .append("` with `-Deval.captureModelRequests=true`.\n\n");
        md.append("Source: Java `ChatModelGateway` via eval stub HTTP server; platform `OpenAICompatibleChat` ");
        md.append("(same messages/tools as C01 from `eval-contexts.jsonl` / parse-repair path).\n\n");

        for (String scenario : scenarios) {
            Path javaFile = captureDir.resolve(scenario + "-java.json");
            Path platformFile = captureDir.resolve(scenario + "-platform.json");
            if (!Files.isRegularFile(javaFile) || !Files.isRegularFile(platformFile)) {
                throw new IllegalStateException("missing capture for " + scenario + " in " + captureDir);
            }
            JsonNode javaBody = mapper.readTree(Files.readString(javaFile, StandardCharsets.UTF_8));
            JsonNode platformBody = mapper.readTree(Files.readString(platformFile, StandardCharsets.UTF_8));
            md.append("## ").append(scenario).append("\n\n");
            md.append("| field | Java | platform | same? |\n");
            md.append("| --- | --- | --- | --- |\n");
            Set<String> keys = new TreeSet<>();
            if (javaBody != null && javaBody.isObject()) {
                for (String name : javaBody.propertyNames()) {
                    keys.add(name);
                }
            }
            if (platformBody != null && platformBody.isObject()) {
                for (String name : platformBody.propertyNames()) {
                    keys.add(name);
                }
            }
            for (String field : COMPARE_FIELDS) {
                md.append(row(field, javaBody.get(field), platformBody.get(field)));
            }
            Set<String> extra = new LinkedHashSet<>(keys);
            extra.removeAll(COMPARE_FIELDS);
            for (String field : extra) {
                md.append(row(field, javaBody.get(field), platformBody.get(field)));
            }
            md.append('\n');
        }
        Files.createDirectories(markdown.getParent());
        Files.writeString(markdown, md.toString(), StandardCharsets.UTF_8);
    }

    private String row(String field, JsonNode java, JsonNode platform) {
        String j = summarize(java);
        String p = summarize(platform);
        boolean same = jsonEquals(java, platform);
        return "| `" + field + "` | " + escape(j) + " | " + escape(p) + " | "
                + (same ? "yes" : "**no**") + " |\n";
    }

    private static boolean jsonEquals(JsonNode a, JsonNode b) {
        if (a == null || a.isNull()) {
            return b == null || b.isNull();
        }
        if (b == null || b.isNull()) {
            return false;
        }
        return a.equals(b);
    }

    private String summarize(JsonNode node) {
        if (node == null || node.isNull()) {
            return "*(absent)*";
        }
        if (node.isArray()) {
            if (node.size() == 0) {
                return "`[]`";
            }
            if ("messages".equals(node.at("/0/role").asText()) || node.path(0).has("role")) {
                return messageSummary(node);
            }
            if (node.path(0).has("type") && node.path(0).path("function").has("name")) {
                return toolSummary(node);
            }
            String full = node.toString();
            if (full.length() > 120) {
                return "`array[" + node.size() + "]` " + abbreviate(full, 80);
            }
            return "`" + abbreviate(full, 100) + "`";
        }
        if (node.isObject()) {
            String full = node.toString();
            if (full.length() > 100) {
                return abbreviate(full, 90);
            }
            return "`" + full + "`";
        }
        return "`" + node.asText() + "`";
    }

    private static String messageSummary(JsonNode messages) {
        List<String> parts = new ArrayList<>();
        for (JsonNode m : messages) {
            String role = m.path("role").asText("?");
            if (m.has("tool_calls")) {
                parts.add(role + "+tools(" + m.path("tool_calls").size() + ")");
            } else if ("tool".equals(role)) {
                parts.add("tool:" + abbreviate(m.path("content").asText(""), 20));
            } else {
                parts.add(role + ":" + abbreviate(m.path("content").asText(""), 24));
            }
        }
        return messages.size() + " msgs [" + String.join(", ", parts) + "]";
    }

    private static String toolSummary(JsonNode tools) {
        List<String> names = new ArrayList<>();
        for (JsonNode t : tools) {
            names.add(t.path("function").path("name").asText("?"));
        }
        return tools.size() + " tools [" + String.join(", ", names) + "]";
    }

    private static String abbreviate(String text, int max) {
        String flat = text.replace('\n', ' ').replace('\r', ' ');
        if (flat.length() <= max) {
            return flat;
        }
        return flat.substring(0, max) + "…";
    }

    private static String escape(String cell) {
        return cell.replace("|", "\\|");
    }
}