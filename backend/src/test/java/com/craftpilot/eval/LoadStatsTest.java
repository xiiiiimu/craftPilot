package com.craftpilot.eval;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Runs in the default build: the S5-5 load summary and its hard checks. */
class LoadStatsTest {

    private static LoadStats.RunSample run(String status, long epoch, long queueMs, long e2eMs, int turns,
                                           int modelReservations, int held) {
        return new LoadStats.RunSample(status, epoch, queueMs, e2eMs, turns, modelReservations, held);
    }

    @Test
    void nearestRankPercentiles() {
        List<Long> values = List.of(10L, 20L, 30L, 40L, 50L, 60L, 70L, 80L, 90L, 100L);

        assertThat(LoadStats.percentile(values, 50)).isEqualTo(50);
        assertThat(LoadStats.percentile(values, 95)).isEqualTo(100);
        assertThat(LoadStats.percentile(List.of(7L), 95)).isEqualTo(7);
        assertThat(LoadStats.percentile(List.of(), 95)).isZero();
    }

    @Test
    void aCleanLevelPassesEveryCheck() {
        Map<String, Object> s = LoadStats.summarize(List.of(
                run("SUCCEEDED", 1, 100, 5000, 3, 3, 0),
                run("FAILED", 1, 300, 7000, 4, 4, 0)), 60_000);

        assertThat(s).containsEntry("runs", 2).containsEntry("terminal", 2).containsEntry("stuck", 0)
                .containsEntry("reclaimed", 0).containsEntry("duplicate_execution", 0)
                .containsEntry("held_reservations", 0).containsEntry("checks_ok", true)
                .containsEntry("completed_per_minute", 2.0);
    }

    @Test
    void aRunLeftRunningIsStuck() {
        Map<String, Object> s = LoadStats.summarize(List.of(
                run("SUCCEEDED", 1, 100, 5000, 3, 3, 0),
                run("RUNNING", 1, 100, 0, 1, 1, 1)), 60_000);

        assertThat(s).containsEntry("stuck", 1).containsEntry("held_reservations", 1)
                .containsEntry("checks_ok", false);
    }

    @Test
    void moreModelReservationsThanTurnsMeansARunExecutedTwice() {
        Map<String, Object> s = LoadStats.summarize(List.of(run("SUCCEEDED", 2, 100, 5000, 3, 5, 0)), 60_000);

        assertThat(s).containsEntry("duplicate_execution", 1).containsEntry("reclaimed", 1)
                .containsEntry("checks_ok", false);
    }

    @Test
    void aReclaimAloneIsReportedButNotAFailure() {
        // a lease that expired and was taken over cleanly: recorded, not a correctness failure
        Map<String, Object> s = LoadStats.summarize(List.of(run("SUCCEEDED", 2, 100, 5000, 3, 3, 0)), 60_000);

        assertThat(s).containsEntry("reclaimed", 1).containsEntry("checks_ok", true);
    }

    @Test
    void latencyPercentilesCoverTerminalRunsOnly() {
        Map<String, Object> s = LoadStats.summarize(List.of(
                run("SUCCEEDED", 1, 100, 4000, 3, 3, 0),
                run("SUCCEEDED", 1, 900, 9000, 3, 3, 0),
                run("RUNNING", 1, 50, 0, 1, 1, 0)), 30_000);

        assertThat(s).containsEntry("queue_p50_ms", 100L).containsEntry("queue_p95_ms", 900L)
                .containsEntry("e2e_p50_ms", 4000L).containsEntry("e2e_p95_ms", 9000L)
                .containsEntry("completed_per_minute", 4.0);
    }
}
