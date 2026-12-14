package com.craftpilot.runtime.context;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Caps research-memory injection: survey-scoped entries first, then {@code publishedAt} descending,
 * stopping at {@code maxItems} / {@code maxTokens} (token estimate matches {@link TokenEstimator}).
 */
public final class ResearchMemorySelection {
    public static final String BACKGROUND_PREFIX =
            "\nBackground and preferences (not evidence; do not cite these memory IDs):";

    public record Item(UUID id, String summary, String scopeType, String scopeKey, OffsetDateTime publishedAt) {
        public Item {
            Objects.requireNonNull(id, "id");
            summary = summary == null ? "" : summary;
            scopeType = scopeType == null ? "" : scopeType;
            scopeKey = scopeKey == null ? "" : scopeKey;
        }

        public String line() {
            return "\n- " + id + ": " + summary;
        }
    }

    public record Result(List<Item> selected, int truncatedCount) {
        public Result {
            selected = List.copyOf(selected);
        }

        public List<UUID> memoryIds() {
            return selected.stream().map(Item::id).toList();
        }

        public String appendToObjective(String objective) {
            StringBuilder background = new StringBuilder(objective == null ? "" : objective);
            background.append(BACKGROUND_PREFIX);
            if (selected.isEmpty()) {
                background.append(" none.");
            } else {
                for (Item entry : selected) {
                    background.append(entry.line());
                }
            }
            return background.toString();
        }
    }

    private ResearchMemorySelection() {
    }

    public static boolean matchesSurvey(Item item, UUID surveyId) {
        if (surveyId == null || item == null) {
            return false;
        }
        return "SURVEY".equals(item.scopeType()) && surveyId.toString().equals(item.scopeKey());
    }

    public static Result select(List<Item> active, UUID surveyId, int maxItems, int maxTokens) {
        int itemCap = Math.max(0, maxItems);
        int tokenCap = Math.max(0, maxTokens);
        if (active == null || active.isEmpty() || itemCap == 0 || tokenCap == 0) {
            int total = active == null ? 0 : active.size();
            return new Result(List.of(), total);
        }

        List<Item> matching = new ArrayList<>();
        List<Item> others = new ArrayList<>();
        for (Item item : active) {
            if (matchesSurvey(item, surveyId)) {
                matching.add(item);
            } else {
                others.add(item);
            }
        }
        Comparator<Item> byPublished = Comparator
                .comparing(Item::publishedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Item::id);
        matching.sort(byPublished);
        others.sort(byPublished);

        List<Item> ordered = new ArrayList<>(matching.size() + others.size());
        ordered.addAll(matching);
        ordered.addAll(others);

        List<Item> selected = new ArrayList<>();
        int tokens = TokenEstimator.estimateText(BACKGROUND_PREFIX);
        for (Item item : ordered) {
            if (selected.size() >= itemCap) {
                break;
            }
            int lineTokens = TokenEstimator.estimateText(item.line());
            if (tokens + lineTokens > tokenCap) {
                break;
            }
            selected.add(item);
            tokens += lineTokens;
        }
        return new Result(selected, ordered.size() - selected.size());
    }
}
