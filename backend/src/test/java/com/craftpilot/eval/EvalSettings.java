package com.craftpilot.eval;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Evaluation run settings from system properties ({@code -Deval.*}) plus provider settings from environment variables
 * or the repository's {@code .env} (environment variables win). Live mode refuses to start without a chat key, an
 * embedding key, or a positive cost cap. Secrets are never included in {@link #describe()}.
 */
record EvalSettings(String mode, BigDecimal maxCostUsd, int repeats, int researchTokenBudget, long stubLatencyMs,
                    Set<String> caseFilter, String chatBaseUrl, String chatKey, String chatModel,
                    String embeddingsBaseUrl, String embeddingsKey, Map<String, Integer> repeatsByCase,
                    String path, String suite) {

    static final String STUB = "stub";
    static final String LIVE = "live";
    /** {@code eval.path}: the Java AgentLoop (default), LangGraph worker, agent platform, or both for comparison. */
    static final String JAVA = "java";
    static final String LG = "lg";
    static final String PLATFORM = "platform";
    static final String COMPARE = "compare";
    /**
     * {@code eval.suite}: {@code runs} (default, the research and adversarial cases), {@code retrieval} (S5-1,
     * Recall@k and MRR of evidence search) or {@code load} (S5-5, concurrent runs against the stub model).
     */
    static final Set<String> SUITES = Set.of("runs", "retrieval", "load", "retrieval-ablation");

    boolean lg() {
        return LG.equals(path);
    }

    boolean platform() {
        return PLATFORM.equals(path);
    }

    boolean compare() {
        return COMPARE.equals(path);
    }

    boolean needsPlatform() {
        return platform() || compare();
    }

    boolean needsInternal() {
        return lg() || needsPlatform();
    }

    boolean live() {
        return LIVE.equals(mode);
    }

    boolean includes(String caseId) {
        return caseFilter.isEmpty() || caseFilter.contains(caseId);
    }

    /** Repeats for one case: {@code eval.repeatsFor} (e.g. {@code C04:5,C32:5}) overrides {@code eval.repeats}. */
    int repeatsFor(String caseId) {
        return repeatsByCase.getOrDefault(caseId, repeats);
    }

    static EvalSettings fromEnvironment() {
        Map<String, String> dotEnv = loadDotEnv(Path.of("..").toAbsolutePath().normalize().resolve(".env"));
        return resolve(System::getProperty, name -> {
            String value = System.getenv(name);
            return value == null || value.isBlank() ? dotEnv.get(name) : value;
        });
    }

    static EvalSettings resolve(Function<String, String> props, Function<String, String> env) {
        String mode = value(props.apply("eval.mode"), STUB).trim().toLowerCase();
        if (!mode.equals(STUB) && !mode.equals(LIVE)) {
            throw new IllegalStateException("eval.mode must be 'stub' or 'live', got '" + mode + "'");
        }
        BigDecimal cap;
        try {
            cap = new BigDecimal(value(props.apply("eval.maxCostUsd"), "0.50").trim());
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("eval.maxCostUsd is not a number", ex);
        }
        if (cap.signum() <= 0) {
            throw new IllegalStateException("eval.maxCostUsd must be a positive USD amount (refusing to run without a cap)");
        }
        int repeats = Integer.parseInt(value(props.apply("eval.repeats"), "1").trim());
        int budget = Integer.parseInt(value(props.apply("eval.researchTokenBudget"), "24000").trim());
        long latency = Long.parseLong(value(props.apply("eval.stubLatencyMs"), "50").trim());
        Set<String> cases = new LinkedHashSet<>();
        Arrays.stream(value(props.apply("eval.cases"), "").split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).forEach(cases::add);
        Map<String, Integer> repeatsByCase = parseRepeatsFor(value(props.apply("eval.repeatsFor"), ""));
        String path = value(props.apply("eval.path"), JAVA).trim().toLowerCase();
        if (!path.equals(JAVA) && !path.equals(LG) && !path.equals(PLATFORM) && !path.equals(COMPARE)) {
            throw new IllegalStateException("eval.path must be 'java', 'lg', 'platform' or 'compare', got '" + path + "'");
        }
        String suite = value(props.apply("eval.suite"), "runs").trim().toLowerCase();
        if (!SUITES.contains(suite)) {
            throw new IllegalStateException("eval.suite must be one of " + SUITES + ", got '" + suite + "'");
        }
        if (suite.equals("load") && mode.equals(LIVE)) {
            throw new IllegalStateException("eval.suite=load runs against the stub model only (eval.mode=stub)");
        }

        if (!mode.equals(LIVE)) {
            return new EvalSettings(mode, cap, repeats, budget, latency, cases, null, null, "gpt-4o-mini", null, null,
                    repeatsByCase, path, suite);
        }
        String openaiKey = env.apply("CRAFTPILOT_OPENAI_API_KEY");
        String chatKey = first(env.apply("CRAFTPILOT_CHAT_API_KEY"), openaiKey);
        if (chatKey == null) {
            throw new IllegalStateException(
                    "eval.mode=live needs CRAFTPILOT_CHAT_API_KEY or CRAFTPILOT_OPENAI_API_KEY (env or .env)");
        }
        if (openaiKey == null) {
            throw new IllegalStateException("eval.mode=live needs CRAFTPILOT_OPENAI_API_KEY for embeddings (env or .env)");
        }
        String openaiBase = first(env.apply("CRAFTPILOT_OPENAI_BASE_URL"), "https://api.openai.com");
        String chatBase = first(env.apply("CRAFTPILOT_CHAT_BASE_URL"), openaiBase);
        String chatModel = first(env.apply("CRAFTPILOT_CHAT_MODEL"), "gpt-4o-mini");
        return new EvalSettings(mode, cap, repeats, budget, latency, cases, chatBase, chatKey, chatModel,
                openaiBase, openaiKey, repeatsByCase, path, suite);
    }

    private static Map<String, Integer> parseRepeatsFor(String raw) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (String entry : raw.split(",")) {
            String item = entry.trim();
            if (item.isEmpty()) {
                continue;
            }
            int colon = item.indexOf(':');
            String caseId = colon < 0 ? "" : item.substring(0, colon).trim();
            int count;
            try {
                count = colon < 0 ? 0 : Integer.parseInt(item.substring(colon + 1).trim());
            } catch (NumberFormatException ex) {
                count = 0;
            }
            if (caseId.isEmpty() || count < 1) {
                throw new IllegalStateException("eval.repeatsFor entries look like CASE:N with N >= 1, got '" + item + "'");
            }
            out.put(caseId, count);
        }
        return Map.copyOf(out);
    }

    /** Safe to log and to write into eval-meta.json: no keys. */
    Map<String, Object> describe() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", mode);
        out.put("path", path);
        out.put("suite", suite);
        out.put("maxCostUsd", maxCostUsd);
        out.put("cases", caseFilter.isEmpty() ? "all" : String.join(",", caseFilter));
        if (!repeatsByCase.isEmpty()) {
            out.put("repeatsFor", String.join(",", repeatsByCase.entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .map(e -> e.getKey() + ":" + e.getValue()).toList()));
        }
        if (live()) {
            out.put("chatBaseUrl", chatBaseUrl);
            out.put("chatKey", "CONFIGURED");
            out.put("embeddingsBaseUrl", embeddingsBaseUrl);
            out.put("embeddingsKey", "CONFIGURED");
        }
        return out;
    }

    static Map<String, String> loadDotEnv(Path file) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) {
            return out;
        }
        try {
            for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String line = raw.strip();
                if (line.isEmpty() || line.startsWith("#") || !line.contains("=")) {
                    continue;
                }
                if (line.startsWith("export ")) {
                    line = line.substring(7).strip();
                }
                int eq = line.indexOf('=');
                String key = line.substring(0, eq).strip();
                String value = line.substring(eq + 1).strip();
                if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                        || value.startsWith("'") && value.endsWith("'"))) {
                    value = value.substring(1, value.length() - 1);
                }
                out.put(key, value);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("cannot read " + file, ex);
        }
        return out;
    }

    private static String value(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String first(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.strip();
        }
        return b == null || b.isBlank() ? null : b.strip();
    }
}
