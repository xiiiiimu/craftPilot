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

        assertThat(s.recallAt5()).isEqualTo(1.0);
        assertThat(s.precisionAt5()).isEqualTo(1.0);
        assertThat(s.reciprocalRank()).isEqualTo(1.0);
        assertThat(s.recallAt10()).isCloseTo(5.0 / 6, within(1e-9));
    }

    @Test
    void recallIsCappedAtKWhenThereAreMoreRelevantItemsThanSlots() {
        // 30 relevant items, top 5 all relevant: standard recall would be 5/30, capped recall is 5/5
        Set<String> relevant = Set.copyOf(java.util.stream.IntStream.range(0, 30).mapToObj(i -> "r" + i).toList());
        RetrievalEval.Scores s = RetrievalEval.score(List.of("r1", "r2", "r3", "r4", "r5"), relevant);

        assertThat(s.recallAt5()).isEqualTo(1.0);
        assertThat(s.relevantCount()).isEqualTo(30);
    }

    @Test
    void reciprocalRankUsesTheFirstRelevantItem() {
        RetrievalEval.Scores s = RetrievalEval.score(List.of("x", "y", "b", "a"), Set.of("a", "b"));

        assertThat(s.reciprocalRank()).isCloseTo(1.0 / 3, within(1e-9));
        assertThat(s.recallAt5()).isEqualTo(1.0);
        assertThat(s.precisionAt5()).isCloseTo(2.0 / 5, within(1e-9));
    }

    @Test
    void nothingRelevantRetrievedScoresZero() {
        RetrievalEval.Scores s = RetrievalEval.score(List.of("x", "y"), Set.of("a"));

        assertThat(s.recallAt5()).isZero();
        assertThat(s.reciprocalRank()).isZero();
    }

    @Test
    void anItemHitTwiceCountsOnceAtItsFirstRank() {
        // several opinions (or chunks) of one message: the message is one item
        RetrievalEval.Scores s = RetrievalEval.score(List.of("a", "a", "a", "a", "a", "b"), Set.of("a", "b"));

        assertThat(s.recallAt5()).isEqualTo(1.0);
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

        assertThat(mean).containsEntry("recall_at_5", 0.5).containsEntry("mrr", 0.5);
    }
}
