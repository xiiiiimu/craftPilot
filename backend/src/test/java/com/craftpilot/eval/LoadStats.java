package com.craftpilot.eval;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * S5-5 load summary for one level (N runs, K worker threads). Hard checks: every run reaches a terminal state, no run
 * is executed twice (more MODEL budget reservations than committed turns), no reservation is left HELD. A reclaimed
 * run (lease_epoch above 1: its lease expired and another claim took it over) is reported but is not by itself a
 * failure, since recovery is the designed behaviour.
 */
final class LoadStats {
    static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "CANCELLED");

    record RunSample(String status, long leaseEpoch, long queueMs, long e2eMs, int turns, int modelReservations,
                     int heldReservations) {}

    private LoadStats() {
    }

    /** Nearest-rank percentile; 0 for an empty list. */
    static long percentile(List<Long> values, int p) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(null);
        int rank = (int) Math.ceil(p / 100.0 * sorted.size());
        return sorted.get(Math.max(rank, 1) - 1);
    }

    /** @param wallMs from the first ticket submitted to the last run finished */
    static Map<String, Object> summarize(List<RunSample> runs, long wallMs) {
        List<RunSample> terminal = runs.stream().filter(r -> TERMINAL.contains(r.status())).toList();
        int stuck = runs.size() - terminal.size();
        int reclaimed = (int) runs.stream().filter(r -> r.leaseEpoch() > 1).count();
        int duplicate = (int) runs.stream().filter(r -> r.modelReservations() > r.turns()).count();
        int held = runs.stream().mapToInt(RunSample::heldReservations).sum();
        List<Long> queue = terminal.stream().map(RunSample::queueMs).toList();
        List<Long> e2e = terminal.stream().map(RunSample::e2eMs).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runs", runs.size());
        out.put("terminal", terminal.size());
        out.put("succeeded", (int) terminal.stream().filter(r -> r.status().equals("SUCCEEDED")).count());
        out.put("failed", (int) terminal.stream().filter(r -> r.status().equals("FAILED")).count());
        out.put("stuck", stuck);
        out.put("reclaimed", reclaimed);
        out.put("duplicate_execution", duplicate);
        out.put("held_reservations", held);
        out.put("wall_ms", wallMs);
        out.put("completed_per_minute", wallMs <= 0 ? 0.0 : Math.round(terminal.size() * 60_000.0 / wallMs * 100) / 100.0);
        out.put("queue_p50_ms", percentile(queue, 50));
        out.put("queue_p95_ms", percentile(queue, 95));
        out.put("e2e_p50_ms", percentile(e2e, 50));
        out.put("e2e_p95_ms", percentile(e2e, 95));
        out.put("checks_ok", stuck == 0 && duplicate == 0 && held == 0);
        return out;
    }
}
