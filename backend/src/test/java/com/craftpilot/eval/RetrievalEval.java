package com.craftpilot.eval;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;

/**
 * S5-1 retrieval evaluation: queries, relevance labels and metrics. The corpus is the opinions dataset (dev split),
 * posted as chat feedback on one sample revision; an item is relevant to a query when the dataset labels it with the
 * query's attribute (any polarity). The labels come from the dataset, not from a model or a new human annotation.
 *
 * <p>The queries are the ones the research agent actually sends to {@code evidence_search} (S4 run logs,
 * {@code docs/evaluation/runs/s4/A}): one attribute word in English or Chinese. "purchase intent" is left out because
 * the opinions dataset has no such attribute.
 */
final class RetrievalEval {
    /** {@code evidence_search} default and the agent's usual {@code topK}. */
    static final int TOP_K = 10;

    record Query(String id, String text, String attribute, String language) {}

    static final List<Query> QUERIES = List.of(
            new Query("Q01", "fabric", "fabric", "en"),
            new Query("Q02", "workmanship", "workmanship", "en"),
            new Query("Q03", "size", "size", "en"),
            new Query("Q04", "color", "color", "en"),
            new Query("Q05", "price", "price", "en"),
            new Query("Q06", "overall opinion", "overall", "en"),
            new Query("Q07", "面料", "fabric", "zh"),
            new Query("Q08", "工艺", "workmanship", "zh"),
            new Query("Q09", "尺寸", "size", "zh"),
            new Query("Q10", "尺码", "size", "zh"),
            new Query("Q11", "颜色", "color", "zh"),
            new Query("Q12", "价格", "price", "zh"));

    /**
     * Metrics of one query (binary relevance). Precision@k: relevant items in the top k divided by k. nDCG@5:
     * DCG of the top 5 divided by the DCG of an ideal list with min(|relevant|, 5) relevant items first. Reciprocal
     * rank: 1 / rank of the first relevant item, 0 if none. Recall is not reported: every attribute has 29-48
     * relevant items, so recall@5 could never exceed 5/29.
     */
    record Scores(double precisionAt5, double precisionAt10, double ndcgAt5, double reciprocalRank, int relevantCount,
                  int retrieved) {}

    private RetrievalEval() {
    }

    static Map<String, Set<String>> relevantByAttribute(JsonNode items) {
        Map<String, Set<String>> out = new TreeMap<>();
        for (JsonNode item : items) {
            for (JsonNode label : item.path("labels")) {
                out.computeIfAbsent(label.path("attribute").asText(), k -> new LinkedHashSet<>())
                        .add(item.path("id").asText());
            }
        }
        out.replaceAll((k, v) -> Set.copyOf(v));
        return out;
    }

    /** @param ranked item ids in rank order as returned (repeats allowed; an item counts at its first rank) */
    static Scores score(List<String> ranked, Set<String> relevant) {
        if (relevant == null || relevant.isEmpty()) {
            throw new IllegalArgumentException("a query needs at least one relevant item");
        }
        List<String> items = List.copyOf(new LinkedHashSet<>(ranked));
        double rr = 0;
        for (int i = 0; i < items.size(); i++) {
            if (relevant.contains(items.get(i))) {
                rr = 1.0 / (i + 1);
                break;
            }
        }
        double dcg = 0;
        for (int i = 0; i < Math.min(5, items.size()); i++) {
            if (relevant.contains(items.get(i))) {
                dcg += 1 / log2(i + 2);
            }
        }
        double ideal = 0;
        for (int i = 0; i < Math.min(5, relevant.size()); i++) {
            ideal += 1 / log2(i + 2);
        }
        return new Scores(hits(items, relevant, 5) / 5.0, hits(items, relevant, 10) / 10.0, dcg / ideal, rr,
                relevant.size(), items.size());
    }

    static Map<String, Double> mean(List<Scores> scores) {
        Map<String, Double> out = new LinkedHashMap<>();
        out.put("precision_at_5", scores.stream().mapToDouble(Scores::precisionAt5).average().orElse(0));
        out.put("precision_at_10", scores.stream().mapToDouble(Scores::precisionAt10).average().orElse(0));
        out.put("ndcg_at_5", scores.stream().mapToDouble(Scores::ndcgAt5).average().orElse(0));
        out.put("mrr", scores.stream().mapToDouble(Scores::reciprocalRank).average().orElse(0));
        return out;
    }

    private static double log2(double x) {
        return Math.log(x) / Math.log(2);
    }

    private static int hits(List<String> items, Set<String> relevant, int k) {
        int n = 0;
        for (int i = 0; i < Math.min(k, items.size()); i++) {
            if (relevant.contains(items.get(i))) {
                n++;
            }
        }
        return n;
    }
}
