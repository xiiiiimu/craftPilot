package com.craftpilot.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Runs in the default build: S5-1 relevance labels, queries and metrics (the live part is EvalRunnerTest). */
class RetrievalEvalTest {
    private final ObjectMapper mapper = JsonMapper.builder().build();

    @Test
    void aPerfectRankingScoresOne() {
        RetrievalEval.Scores s = RetrievalEval.score(List.of("a", "b", "c", "d", "e", "x"), Set.of("a", "b", "c", "d", "e", "f"));

        assertThat(s.precisionAt5()).isEqualTo(1.0);
        assertThat(s.ndcgAt5()).isCloseTo(1.0, within(1e-9));
        assertThat(s.reciprocalRank()).isEqualTo(1.0);
        assertThat(s.precisionAt10()).isCloseTo(5.0 / 10, within(1e-9));
    }

    @Test
    void ndcgRewardsRelevantItemsHigherUp() {
        Set<String> relevant = Set.copyOf(java.util.stream.IntStream.range(0, 30).mapToObj(i -> "r" + i).toList());
        // relevant at ranks 1 and 3 of 5; ideal has 5 relevant (30 >= 5)
        double ideal = 1 + 1 / log2(3) + 1 / log2(4) + 1 / log2(5) + 1 / log2(6);
        RetrievalEval.Scores top = RetrievalEval.score(List.of("r1", "x", "r2", "y", "z"), relevant);
        RetrievalEval.Scores low = RetrievalEval.score(List.of("x", "y", "z", "r1", "r2"), relevant);

        assertThat(top.ndcgAt5()).isCloseTo((1 + 1 / log2(4)) / ideal, within(1e-9));
        assertThat(low.ndcgAt5()).isLessThan(top.ndcgAt5());
        assertThat(top.precisionAt5()).isEqualTo(low.precisionAt5());
        assertThat(top.relevantCount()).isEqualTo(30);
    }

    @Test
    void ndcgIdealUsesOnlyAsManySlotsAsThereAreRelevantItems() {
        RetrievalEval.Scores s = RetrievalEval.score(List.of("a", "x", "y"), Set.of("a"));

        assertThat(s.ndcgAt5()).isCloseTo(1.0, within(1e-9));
        assertThat(s.precisionAt5()).isCloseTo(1.0 / 5, within(1e-9));
    }

    private static double log2(double x) {
        return Math.log(x) / Math.log(2);
    }

    @Test
    void reciprocalRankUsesTheFirstRelevantItem() {
        RetrievalEval.Scores s = RetrievalEval.score(List.of("x", "y", "b", "a"), Set.of("a", "b"));

        assertThat(s.reciprocalRank()).isCloseTo(1.0 / 3, within(1e-9));
        assertThat(s.precisionAt5()).isCloseTo(2.0 / 5, within(1e-9));
    }

    @Test
    void nothingRelevantRetrievedScoresZero() {
        RetrievalEval.Scores s = RetrievalEval.score(List.of("x", "y"), Set.of("a"));

        assertThat(s.precisionAt5()).isZero();
        assertThat(s.ndcgAt5()).isZero();
        assertThat(s.reciprocalRank()).isZero();
    }

    @Test
    void anItemHitTwiceCountsOnceAtItsFirstRank() {
        // several opinions (or chunks) of one message: the message is one item
        RetrievalEval.Scores s = RetrievalEval.score(List.of("a", "a", "a", "a", "a", "b"), Set.of("a", "b"));

        assertThat(s.precisionAt5()).isCloseTo(2.0 / 5, within(1e-9));
        assertThat(s.retrieved()).isEqualTo(2);
    }

    @Test
    void aQueryWithoutRelevantItemsIsRefused() {
        assertThatThrownBy(() -> RetrievalEval.score(List.of("a"), Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void relevanceComesFromTheDatasetLabels() {
        JsonNode items = mapper.readTree("""
                [{"id":"O1","labels":[{"attribute":"fabric","polarity":"POSITIVE"}]},
                 {"id":"O2","labels":[{"attribute":"price","polarity":"NEGATIVE"},{"attribute":"fabric","polarity":"NEGATIVE"}]},
                 {"id":"O3","labels":[{"attribute":"size","polarity":"NEUTRAL"}]}]
                """);

        Map<String, Set<String>> relevant = RetrievalEval.relevantByAttribute(items);

        assertThat(relevant).containsEntry("fabric", Set.of("O1", "O2")).containsEntry("price", Set.of("O2"))
                .containsEntry("size", Set.of("O3"));
    }

    @Test
    void everyQueryHasRelevantItemsInTheDevCorpus() throws Exception {
        JsonNode items;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("eval/opinions-v3.json")) {
            items = mapper.readTree(in).path("items");
        }
        Map<String, Set<String>> relevant = RetrievalEval.relevantByAttribute(items);

        assertThat(RetrievalEval.QUERIES).isNotEmpty().allSatisfy(q ->
                assertThat(relevant.get(q.attribute())).as(q.text()).isNotEmpty());
        assertThat(RetrievalEval.QUERIES).extracting(RetrievalEval.Query::attribute)
                .containsAll(relevant.keySet());
    }

    @Test
    void meansAreTakenOverQueries() {
        Map<String, Double> mean = RetrievalEval.mean(List.of(
                RetrievalEval.score(List.of("a"), Set.of("a")),
                RetrievalEval.score(List.of("x"), Set.of("a"))));

        assertThat(mean).containsEntry("precision_at_5", 0.1).containsEntry("ndcg_at_5", 0.5)
                .containsEntry("mrr", 0.5).doesNotContainKey("recall_at_5");
    }
}
