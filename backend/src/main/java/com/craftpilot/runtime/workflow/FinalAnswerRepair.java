package com.craftpilot.runtime.workflow;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * U0-2 local stages of the final-answer repair chain. Stage 4 (a model call) lives in {@link AgentLoop}.
 * A stage succeeds when the text yields a JSON object with a textual {@code recommendation}.
 */
@Component
public final class FinalAnswerRepair {
    public record Result(String content, String stage, boolean parsed) {}

    private final ObjectMapper mapper;

    public FinalAnswerRepair(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** Stages 1–3. {@code stage} is {@code strict}, {@code extract}, {@code local}, or {@code unrepaired}. */
    public Result repairLocally(String content) {
        if (strictlyParseable(content)) {
            return new Result(content, "strict", true);
        }
        if (extractable(content)) {
            return new Result(content, "extract", true);
        }
        String local = localRepair(content);
        if (extractable(local) || strictlyParseable(local)) {
            return new Result(local, "local", true);
        }
        return new Result(content, "unrepaired", false);
    }

    public boolean strictlyParseable(String content) {
        if (content == null) {
            return false;
        }
        String trimmed = content.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            return false;
        }
        return hasTextualRecommendation(readObject(trimmed));
    }

    public boolean extractable(String content) {
        if (content == null) {
            return false;
        }
        int start = content.indexOf('{');
        int end = content.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return false;
        }
        return hasTextualRecommendation(readObject(content.substring(start, end + 1)));
    }

    public String localRepair(String content) {
        if (content == null) {
            return "";
        }
        String text = content;
        text = text.replace("```json", "```");
        text = text.replace("```JSON", "```");
        text = text.replace("```", "");
        text = text.replaceAll(",\\s*}", "}");
        text = text.replaceAll(",\\s*]", "]");
        return text.trim();
    }

    public String recommendationOf(String content) {
        if (content == null) {
            return null;
        }
        String trimmed = content.trim();
        JsonNode node = readObject(trimmed);
        if (!hasTextualRecommendation(node)) {
            int start = content.indexOf('{');
            int end = content.lastIndexOf('}');
            if (start >= 0 && end > start) {
                node = readObject(content.substring(start, end + 1));
            }
        }
        return hasTextualRecommendation(node) ? node.path("recommendation").asText() : null;
    }

    /** True when the original text contains PRODUCE, REVISE, TRIAL, or HOLD as a whole word. */
    public boolean hasConclusionWord(String original) {
        if (original == null) {
            return false;
        }
        for (String value : FinalAnswerValidator.RECOMMENDATIONS) {
            if (containsWord(original, value)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The repaired recommendation must be a conclusion word that appears in the original text.
     * An original with none of PRODUCE, REVISE, TRIAL, or HOLD cannot be repaired.
     */
    public boolean conclusionPreserved(String original, String repaired) {
        String next = recommendationOf(repaired);
        if (next == null || !hasConclusionWord(original)) {
            return false;
        }
        for (String value : FinalAnswerValidator.RECOMMENDATIONS) {
            if (value.equals(next) && containsWord(original, value)) {
                return true;
            }
        }
        return false;
    }

    public Map<String, Object> repairPrompt(String original) {
        Map<String, Object> system = new LinkedHashMap<>();
        system.put("role", "system");
        system.put("content", "Convert the existing research answer into the required JSON object. "
                + "Do not change the conclusion. Keep the same recommendation, summary meaning, and evidence ids. "
                + "Return only the JSON object.");
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("role", "user");
        user.put("content", original == null ? "" : original);
        return Map.of("messages", java.util.List.of(system, user));
    }

    private JsonNode readObject(String json) {
        try {
            JsonNode node = mapper.readTree(json);
            return node != null && node.isObject() ? node : null;
        } catch (Exception ex) {
            return null;
        }
    }

    private static boolean hasTextualRecommendation(JsonNode node) {
        return node != null && node.path("recommendation").isString();
    }

    private static boolean containsWord(String text, String word) {
        int from = 0;
        while (from <= text.length() - word.length()) {
            int at = text.indexOf(word, from);
            if (at < 0) {
                return false;
            }
            boolean left = at == 0 || !Character.isLetterOrDigit(text.charAt(at - 1));
            int after = at + word.length();
            boolean right = after >= text.length() || !Character.isLetterOrDigit(text.charAt(after));
            if (left && right) {
                return true;
            }
            from = at + 1;
        }
        return false;
    }
}
