package kolbooking.datn.ai.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class AiPlanning {
    private AiPlanning() {}

    public enum Intent { SEARCH, DETAIL, COMPARE, PACKAGES, CAMPAIGN, DRAFT, CLARIFY, OUT_OF_SCOPE }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Criteria(String categorySlug, List<String> platforms, Long minFollowers, Long maxFollowers,
                           String minBudgetVnd, String maxBudgetVnd, String city, String country,
                           String gender, String serviceType, String goal) {
        public static Criteria empty() {
            return new Criteria(null, null, null, null, null, null, null, null, null, null, null);
        }
    }

    public record State(Criteria required, Criteria preferred, List<String> clarificationSlots,
                        List<String> selectedIds, Map<String, String> brief) {
        public static State empty() {
            return new State(Criteria.empty(), Criteria.empty(), List.of(), List.of(), Map.of());
        }
    }

    public record CategoryOption(String slug, String name) {}
    public record Request(int schemaVersion, UUID turnId, String locale, String message,
                          State state, List<CategoryOption> catalog) {}
    public record Delta(Map<String, JsonNode> set, List<String> clear) {}
    public record ToolCall(String name, JsonNode arguments) {}
    public record Plan(Intent intent, Delta delta, List<String> clarificationSlots, ToolCall toolCall) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Result(String type, PublicState criteriaState, boolean structuredFallbackAvailable,
                         List<AiKolMatch> matches, boolean hasMore, String rankingScope,
                         AiComparisonResponse comparison) {}

    public record PublicState(PublicCriteria required, PublicCriteria preferred, List<String> clarificationSlots,
                              List<String> selectedIds, Map<String, String> brief) {
        public static PublicState from(State state) {
            return new PublicState(new PublicCriteria(state.required()), new PublicCriteria(state.preferred()),
                    state.clarificationSlots(), state.selectedIds(), state.brief());
        }
    }

    // Decimal strings preserve follower and VND precision in JS clients.
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PublicCriteria(String categorySlug, List<String> platforms, String minFollowers, String maxFollowers,
                                 String minBudgetVnd, String maxBudgetVnd, String city, String country,
                                 String gender, String serviceType, String goal) {
        public PublicCriteria(Criteria c) {
            this(c.categorySlug(), c.platforms(), decimal(c.minFollowers()), decimal(c.maxFollowers()), c.minBudgetVnd(),
                    c.maxBudgetVnd(), c.city(), c.country(), c.gender(), c.serviceType(), c.goal());
        }

        private static String decimal(Long number) { return number == null ? null : number.toString(); }
    }
}
