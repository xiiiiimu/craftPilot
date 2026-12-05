package com.craftpilot.eval;

import com.craftpilot.common.ApiFailure;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * S5 item 7, {@code -Deval.fault=search-first}: the first {@code evidence_search} of every run fails. The runner arms
 * the fault before each run (runs are sequential) and the spied retrieval service throws the returned failure on the
 * first search after arming, so the call takes ToolBroker's real failure path ({@code FAILED_FINAL}, the model gets
 * {@code {"ok": false, "error": <code>}}). Error codes are drawn from {@link #CODES} with a fixed seed.
 */
final class EvalFault {

    static final String SEARCH_FIRST = "search-first";
    static final List<String> CODES = List.of("TOOL_TIMEOUT", "UPSTREAM_UNAVAILABLE", "INTERNAL_ERROR");
    static final long SEED = 20261206L;

    /** One evidence_search invocation of a run, in call order. */
    record Search(String status, String errorCode, String query) {}

    private final boolean enabled;
    private final Random random = new Random(SEED);
    private boolean armed;
    private boolean fired;
    private String code = "";

    private EvalFault(boolean enabled) {
        this.enabled = enabled;
    }

    static EvalFault fromProperty(String raw) {
        String mode = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (!mode.isEmpty() && !mode.equals(SEARCH_FIRST)) {
            throw new IllegalStateException("eval.fault must be empty or '" + SEARCH_FIRST + "', got '" + raw + "'");
        }
        return new EvalFault(!mode.isEmpty());
    }

    boolean enabled() {
        return enabled;
    }

    /** Before each run: the next search fails with the next code. */
    synchronized void arm() {
        armed = enabled;
        fired = false;
        code = enabled ? CODES.get(random.nextInt(CODES.size())) : "";
    }

    /** From the spied search: the failure to throw, once per arming, or null to call through. */
    synchronized ApiFailure fire() {
        if (!armed) {
            return null;
        }
        armed = false;
        fired = true;
        return ApiFailure.unavailable(code, "evaluation fault injection");
    }

    synchronized boolean fired() {
        return fired;
    }

    synchronized String code() {
        return code;
    }

    /** eval-runs.csv columns for the run just finished. */
    Map<String, Object> columns(List<Search> searches) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean injected = fired() && !searches.isEmpty() && "FAILED_FINAL".equals(searches.get(0).status());
        int after = 0;
        int sameQuery = 0;
        if (injected) {
            List<Search> rest = searches.subList(1, searches.size());
            after = (int) rest.stream().filter(s -> "SUCCEEDED".equals(s.status())).count();
            sameQuery = !rest.isEmpty() && norm(rest.get(0).query()).equals(norm(searches.get(0).query())) ? 1 : 0;
        }
        // fired = the spy threw; injected = the ledger shows it (first search FAILED_FINAL). The system gate
        // compares the two and the codes.
        out.put("fault_fired", fired() ? 1 : 0);
        out.put("fault_code", fired() ? code() : "");
        out.put("fault_injected", injected ? 1 : 0);
        out.put("fault_error", injected ? searches.get(0).errorCode() : "");
        out.put("searches_after_fault", after);
        out.put("same_query_retry", sameQuery);
        return out;
    }

    private static String norm(String query) {
        return query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
    }
}
