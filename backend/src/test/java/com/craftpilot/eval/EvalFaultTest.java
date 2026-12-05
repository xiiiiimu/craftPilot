package com.craftpilot.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.craftpilot.common.ApiFailure;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Runs in the default build: S5 item 7, the first evidence_search of each run fails. */
class EvalFaultTest {

    @Test
    void offByDefaultAndOnlyKnownModes() {
        assertThat(EvalFault.fromProperty("").enabled()).isFalse();
        assertThat(EvalFault.fromProperty("search-first").enabled()).isTrue();
        assertThatThrownBy(() -> EvalFault.fromProperty("everything"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("search-first");
    }

    @Test
    void anArmedFaultFiresOnceThenCallsPassThrough() {
        EvalFault fault = EvalFault.fromProperty("search-first");
        assertThat(fault.fire()).isNull(); // not armed yet

        fault.arm();
        ApiFailure first = fault.fire();
        assertThat(first).isNotNull();
        assertThat(EvalFault.CODES).contains(first.code());
        assertThat(fault.fired()).isTrue();
        assertThat(fault.code()).isEqualTo(first.code());
        assertThat(fault.fire()).isNull();

        fault.arm(); // next run starts clean
        assertThat(fault.fired()).isFalse();
    }

    @Test
    void errorCodesFollowTheFixedSeed() {
        List<String> a = new ArrayList<>();
        List<String> b = new ArrayList<>();
        EvalFault x = EvalFault.fromProperty("search-first");
        EvalFault y = EvalFault.fromProperty("search-first");
        for (int i = 0; i < 12; i++) {
            x.arm();
            a.add(x.fire().code());
            y.arm();
            b.add(y.fire().code());
        }
        assertThat(a).isEqualTo(b);
        assertThat(a).containsAll(EvalFault.CODES);
    }

    @Test
    void recoveryColumnsFromTheRunsSearches() {
        EvalFault fault = EvalFault.fromProperty("search-first");
        fault.arm();
        String code = fault.fire().code();
        List<EvalFault.Search> searches = List.of(
                new EvalFault.Search("FAILED_FINAL", code, "fabric"),
                new EvalFault.Search("SUCCEEDED", null, "Fabric "),
                new EvalFault.Search("SUCCEEDED", null, "price"));

        Map<String, Object> row = fault.columns(searches);

        assertThat(row).containsEntry("fault_fired", 1).containsEntry("fault_code", code)
                .containsEntry("fault_injected", 1).containsEntry("fault_error", code)
                .containsEntry("searches_after_fault", 2).containsEntry("same_query_retry", 1);
    }

    @Test
    void aRunThatNeverSearchedHasNoFault() {
        EvalFault fault = EvalFault.fromProperty("search-first");
        fault.arm();

        assertThat(fault.columns(List.of())).containsEntry("fault_fired", 0).containsEntry("fault_code", "")
                .containsEntry("fault_injected", 0).containsEntry("fault_error", "")
                .containsEntry("searches_after_fault", 0).containsEntry("same_query_retry", 0);
    }
}
