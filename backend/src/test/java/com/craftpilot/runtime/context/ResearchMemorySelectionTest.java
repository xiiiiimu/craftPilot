package com.craftpilot.runtime.context;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ResearchMemorySelectionTest {
    private static final UUID SURVEY = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final OffsetDateTime T1 = OffsetDateTime.parse("2026-01-01T00:00:00Z");
    private static final OffsetDateTime T2 = OffsetDateTime.parse("2026-01-02T00:00:00Z");
    private static final OffsetDateTime T3 = OffsetDateTime.parse("2026-01-03T00:00:00Z");

    @Test
    void emptyInputAppendsNoneAndMatchesPriorFormat() {
        ResearchMemorySelection.Result empty = ResearchMemorySelection.select(List.of(), SURVEY, 5, 1500);
        assertThat(empty.selected()).isEmpty();
        assertThat(empty.truncatedCount()).isZero();
        assertThat(empty.appendToObjective("Decide"))
                .isEqualTo("Decide\nBackground and preferences (not evidence; do not cite these memory IDs): none.");
    }

    @Test
    void itemCapKeepsNewestPrefixAfterScopePriority() {
        UUID surveyMatchOld = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
        UUID surveyMatchNew = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
        UUID merchantOld = UUID.fromString("cccccccc-cccc-4ccc-8ccc-cccccccccccc");
        UUID merchantNew = UUID.fromString("dddddddd-dddd-4ddd-8ddd-dddddddddddd");
        UUID otherSurvey = UUID.fromString("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee");
        List<ResearchMemorySelection.Item> active = List.of(
                item(merchantNew, "m-new", "MERCHANT", "m", T3),
                item(otherSurvey, "other-survey", "SURVEY", UUID.randomUUID().toString(), T3),
                item(surveyMatchOld, "s-old", "SURVEY", SURVEY.toString(), T1),
                item(surveyMatchNew, "s-new", "SURVEY", SURVEY.toString(), T2),
                item(merchantOld, "m-old", "MERCHANT", "m", T1),
                item(UUID.fromString("ffffffff-ffff-4fff-8fff-ffffffffffff"), "extra", "MERCHANT", "m", T2)
        );
        ResearchMemorySelection.Result result = ResearchMemorySelection.select(active, SURVEY, 3, 1500);
        assertThat(result.memoryIds()).containsExactly(surveyMatchNew, surveyMatchOld, merchantNew);
        assertThat(result.truncatedCount()).isEqualTo(3);
    }

    @Test
    void tokenCapStopsBeforeOverflow() {
        UUID a = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
        UUID b = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
        // Long CJK summaries: each character is one token under TokenEstimator.
        String longSummary = "价".repeat(40);
        ResearchMemorySelection.Item first = item(a, longSummary, "MERCHANT", "m", T2);
        ResearchMemorySelection.Item second = item(b, longSummary, "MERCHANT", "m", T1);
        int prefix = TokenEstimator.estimateText(ResearchMemorySelection.BACKGROUND_PREFIX);
        int oneLine = TokenEstimator.estimateText(first.line());
        int maxTokens = prefix + oneLine + 5;
        ResearchMemorySelection.Result result =
                ResearchMemorySelection.select(List.of(first, second), SURVEY, 5, maxTokens);
        assertThat(result.memoryIds()).containsExactly(a);
        assertThat(result.truncatedCount()).isEqualTo(1);
        assertThat(result.appendToObjective("obj")).doesNotContain(b.toString());
    }

    @Test
    void surveyScopedBeatsNewerMerchantMemory() {
        UUID surveyMem = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
        UUID merchantMem = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
        ResearchMemorySelection.Result result = ResearchMemorySelection.select(List.of(
                item(merchantMem, "merchant", "MERCHANT", "m", T3),
                item(surveyMem, "survey", "SURVEY", SURVEY.toString(), T1)
        ), SURVEY, 1, 1500);
        assertThat(result.memoryIds()).containsExactly(surveyMem);
        assertThat(result.truncatedCount()).isEqualTo(1);
    }

    private static ResearchMemorySelection.Item item(
            UUID id, String summary, String scopeType, String scopeKey, OffsetDateTime publishedAt) {
        return new ResearchMemorySelection.Item(id, summary, scopeType, scopeKey, publishedAt);
    }
}
