package kolbooking.datn.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import kolbooking.datn.ai.dto.AiPlanning.*;
import kolbooking.datn.ai.tool.AiToolRegistry;
import kolbooking.datn.ai.tool.KolComparisonTool;
import kolbooking.datn.ai.tool.KolSearchTool;
import kolbooking.datn.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

class AiCriteriaValidatorTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AiCriteriaValidator validator =
            new AiCriteriaValidator(new AiToolRegistry(new KolSearchTool(), new KolComparisonTool(new ObjectMapper())));
    private final List<CategoryOption> catalog = List.of(new CategoryOption("beauty", "Làm đẹp"));

    @Test
    void replacesAndClearsWithoutLosingUntouchedCriteria() throws Exception {
        State initial = apply(State.empty(), """
                {"set":{"required.platforms":["tiktok"],"required.categorySlug":"beauty",
                "required.maxBudgetVnd":"8000000","preferred.minFollowers":9999999999},"clear":[]}
                """, List.of());
        State updated = apply(initial, """
                {"set":{"required.platforms":["YouTube"]},"clear":["required.maxBudgetVnd"]}
                """, List.of());
        assertThat(updated.required().platforms()).containsExactly("YOUTUBE");
        assertThat(updated.required().categorySlug()).isEqualTo("beauty");
        assertThat(updated.required().maxBudgetVnd()).isNull();
        assertThat(updated.preferred().minFollowers()).isEqualTo(9999999999L);
    }

    @Test
    void ambiguousOrConflictingBudgetDoesNotReplacePreviousConstraints() throws Exception {
        State initial = apply(State.empty(), """
                {"set":{"required.minBudgetVnd":"1000000","required.maxBudgetVnd":"8000000"}}
                """, List.of());
        State conflict = apply(initial, """
                {"set":{"required.minBudgetVnd":"9000000"}}
                """, List.of());
        assertThat(conflict.required()).isEqualTo(initial.required());
        assertThat(conflict.clarificationSlots()).containsExactly("BUDGET");
        State ambiguous = apply(initial, """
                {"set":{"required.maxBudgetVnd":"17000000"}}
                """, List.of("BUDGET_SCOPE"));
        assertThat(ambiguous.required()).isEqualTo(initial.required());
    }

    @Test
    void rejectsUnknownFieldsAndUnenabledTool() throws Exception {
        assertThatThrownBy(() -> apply(State.empty(), """
                {"set":{"required.brandId":17}}
                """, List.of())).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo("AI_SERVICE_BAD_RESPONSE"));
        Plan tool = new Plan(Intent.DRAFT, null, List.of(), new ToolCall("create_booking_draft", json.createObjectNode()));
        assertThatThrownBy(() -> validator.apply(State.empty(), tool, catalog)).isInstanceOf(BusinessException.class);
    }

    @Test
    void onlyRegisteredSearchToolIsExecutableAndOnlyWithoutOpenClarifications() throws Exception {
        var applied = validator.apply(State.empty(), new Plan(Intent.SEARCH,
                json.readValue("{\"set\":{\"required.city\":\"Hà Nội\"}}", Delta.class), List.of(),
                new ToolCall(KolSearchTool.NAME, json.readValue("{\"limit\":50}", com.fasterxml.jackson.databind.JsonNode.class))),
                catalog);
        assertThat(applied.search().limit()).isEqualTo(20);
        assertThatThrownBy(() -> validator.apply(State.empty(), new Plan(Intent.SEARCH, null, List.of("CATEGORY"),
                new ToolCall(KolSearchTool.NAME, null)), catalog))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("AI_SERVICE_BAD_RESPONSE"));
        assertThatThrownBy(() -> validator.apply(State.empty(), new Plan(Intent.SEARCH, null, List.of(),
                new ToolCall(KolSearchTool.NAME, json.readValue("{\"kolId\":7}", com.fasterxml.jackson.databind.JsonNode.class))),
                catalog)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo("AI_SERVICE_BAD_RESPONSE"));
        assertThatThrownBy(() -> validator.apply(State.empty(), new Plan(Intent.SEARCH, null, List.of(),
                new ToolCall(KolComparisonTool.NAME, json.readValue("{\"kolIds\":[1,2]}",
                        com.fasterxml.jackson.databind.JsonNode.class))), catalog))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("AI_SERVICE_BAD_RESPONSE"));
        var compare = validator.apply(State.empty(), new Plan(Intent.COMPARE, null, List.of(),
                new ToolCall(KolComparisonTool.NAME, json.readValue("{\"kolIds\":[1,2]}",
                        com.fasterxml.jackson.databind.JsonNode.class))), catalog);
        assertThat(compare.compare().kolIds()).containsExactly(1L, 2L);
    }

    @Test
    void publicProjectionKeepsFollowerPrecisionAndInventedCategoryRequiresClarification() throws Exception {
        State state = apply(State.empty(), """
                {"set":{"required.categorySlug":"not-in-catalog","required.minFollowers":9007199254740993}}
                """, List.of());
        assertThat(state.required().categorySlug()).isNull();
        assertThat(state.clarificationSlots()).containsExactly("CATEGORY");
        assertThat(PublicState.from(state).required().minFollowers()).isEqualTo("9007199254740993");
    }

    private State apply(State prior, String delta, List<String> slots) throws Exception {
        return validator.apply(prior, new Plan(Intent.SEARCH, json.readValue(delta, Delta.class), slots, null), catalog)
                .state();
    }
}
