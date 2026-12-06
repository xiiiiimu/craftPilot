package com.craftpilot.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import com.craftpilot.retrieval.RetrievalService.Hit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** S5-1 R2: RRF ties must not depend on random evidence ids (UUID.compareTo is signed, so 7fff... sorts last). */
class RetrievalRrfTest {

    private static Hit hit(String evidence, String chunk) {
        return new Hit(UUID.fromString(evidence), UUID.fromString(chunk), 0, 0.5, "x", "s");
    }

    @Test
    void equalFusedScoresKeepTheOrderTheHitsFirstAppeared() {
        Hit a = hit("7fffffff-ffff-4fff-bfff-ffffffffffff", "10000000-0000-4000-8000-000000000001");
        Hit b = hit("00000000-0000-4000-8000-000000000001", "20000000-0000-4000-8000-000000000002");

        // a is 1st lexical and 2nd vector, b the reverse: equal RRF scores.
        List<Hit> fused = RetrievalService.rrf(List.of(a, b), List.of(b, a), 5);

        assertThat(fused).extracting(Hit::evidenceId).containsExactly(a.evidenceId(), b.evidenceId());
        assertThat(fused.get(0).score()).isEqualTo(fused.get(1).score());
    }
}
