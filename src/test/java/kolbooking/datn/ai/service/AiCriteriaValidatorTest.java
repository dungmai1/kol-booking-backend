package kolbooking.datn.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import kolbooking.datn.ai.dto.AiPlanning.*;
import kolbooking.datn.ai.tool.AiToolRegistry;
import kolbooking.datn.ai.tool.KolComparisonTool;
import kolbooking.datn.ai.tool.KolSearchTool;
import kolbooking.datn.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

@ExtendWith(OutputCaptureExtension.class)
class AiCriteriaValidatorTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AiCriteriaValidator validator =
            new AiCriteriaValidator(new AiToolRegistry(new KolSearchTool(), new KolComparisonTool(new ObjectMapper())));
    private final List<CategoryOption> catalog = List.of(new CategoryOption("beauty", "Beauty"),
            new CategoryOption("fashion", "Fashion"));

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
    void conflictingBoundsAskAgainAndAmbiguousScopedBudgetNeverKeepsTheOldBound() throws Exception {
        State initial = apply(State.empty(), """
                {"set":{"required.minBudgetVnd":"1000000","required.maxBudgetVnd":"8000000"}}
                """, List.of());
        State conflict = apply(initial, """
                {"set":{"required.minBudgetVnd":"9000000"}}
                """, List.of());
        assertThat(conflict.required()).isEqualTo(initial.required());
        assertThat(conflict.clarificationSlots()).containsExactly("BUDGET");

        // "tổng ngân sách chiến dịch" cannot replace a package bound, and the old bound must not
        // survive beside the scope question as if it still described this turn.
        AiCriteriaValidator.Applied ambiguous = validator.apply(initial, new Plan(Intent.CLARIFY,
                        json.readValue("{\"set\":{\"required.maxBudgetVnd\":\"17000000\"}}", Delta.class),
                        List.of("BUDGET_SCOPE"), null), catalog,
                AiRefinementHints.read("tổng ngân sách chiến dịch 17 triệu", catalog, List.of()));
        assertThat(ambiguous.state().required().minBudgetVnd()).isNull();
        assertThat(ambiguous.state().required().maxBudgetVnd()).isNull();
        assertThat(ambiguous.state().clarificationSlots()).containsExactly("BUDGET_SCOPE");
    }

    @Test
    void normalisesValuesThePlannerSpelledDifferentlyInsteadOfRejectingTheTurn() throws Exception {
        State state = apply(State.empty(), """
                {"set":{"required.maxFollowers":"300000","required.platforms":"tiktok","required.kolIds":[44,73]}}
                """, List.of());
        assertThat(state.required().maxFollowers()).isEqualTo(300000L);
        assertThat(state.required().platforms()).containsExactly("TIKTOK");
        assertThat(state.clarificationSlots()).isEmpty();
    }

    @Test
    void clearThenSetOfOneFieldKeepsTheLastWord() throws Exception {
        State initial = apply(State.empty(), """
                {"set":{"required.maxBudgetVnd":"8000000"}}
                """, List.of());
        State updated = apply(initial, """
                {"clear":["required.maxBudgetVnd"],"set":{"required.maxBudgetVnd":"20000000"}}
                """, List.of());
        assertThat(updated.required().maxBudgetVnd()).isEqualTo("20000000");
    }

    @Test
    void unknownCriterionFieldIsIgnoredWhileAnUnregisteredToolIsStillRejected() throws Exception {
        State state = apply(State.empty(), """
                {"set":{"required.brandId":17,"required.city":"Hà Nội"}}
                """, List.of());
        assertThat(state.required().city()).isEqualTo("Hà Nội");
        assertThat(state.required().categorySlug()).isNull();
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

    @Test
    void thePlansOwnValuesWinOverTheMessageHints() throws Exception {
        AiCriteriaValidator.Applied applied = validator.apply(State.empty(), new Plan(Intent.SEARCH,
                json.readValue("""
                        {"set":{"required.categorySlug":"beauty","required.platforms":["TIKTOK"],
                        "required.maxBudgetVnd":"9000000","required.minFollowers":50000,"required.maxFollowers":200000}}
                        """, Delta.class), List.of(), null), catalog,
                AiRefinementHints.read("Tìm KOL TikTok làm đẹp, mỗi gói dưới 8 triệu, 50k đến 200k follower", catalog, List.of()));

        Criteria required = applied.state().required();
        assertThat(required.maxBudgetVnd()).isEqualTo("9000000");
        assertThat(required.minFollowers()).isEqualTo(50000L);
        assertThat(required.maxFollowers()).isEqualTo(200000L);
        assertThat(applied.state().clarificationSlots()).isEmpty();
    }

    @Test
    void aRefinementAnswersTheFollowerQuestionThePlannerAskedAgain() throws Exception {
        State prior = searchState();
        AiCriteriaValidator.Applied applied = validator.apply(prior,
                new Plan(Intent.CLARIFY, null, List.of("FOLLOWERS"), null), catalog,
                AiRefinementHints.read("dưới 300k follower", catalog, List.of()));

        Criteria required = applied.state().required();
        assertThat(required.maxFollowers()).isEqualTo(300000L);
        assertThat(required.minFollowers()).isEqualTo(50000L);
        assertThat(required.maxBudgetVnd()).isEqualTo("8000000");
        assertThat(applied.state().clarificationSlots()).isEmpty();
        assertThat(applied.fulfilledByMessage()).isTrue();
    }

    @Test
    void aTopicSwitchDropsTheOldTopicAndKeepsWhatTheNewOneStates() throws Exception {
        State prior = searchState();
        Plan switchPlan = new Plan(Intent.CLARIFY, json.readValue("""
                {"set":{},"clear":["required.categorySlug","required.platforms",
                "required.minFollowers","required.maxFollowers"]}
                """, Delta.class), List.of("CATEGORY", "BUDGET_SCOPE", "LOCATION"), null);
        AiCriteriaValidator.Applied applied = validator.apply(prior, switchPlan, catalog,
                AiRefinementHints.read(
                        "Tôi muốn tăng nhận diện thương hiệu cho sản phẩm sữa, ngân sách 20 triệu, khu vực Hà Nội",
                        catalog, List.of()));

        Criteria required = applied.state().required();
        assertThat(required.categorySlug()).isNull();
        assertThat(required.platforms()).isNull();
        assertThat(required.minFollowers()).isNull();
        assertThat(required.maxBudgetVnd()).isEqualTo("20000000");
        assertThat(required.city()).isEqualTo("Hà Nội");
        assertThat(applied.state().clarificationSlots()).containsExactly("CATEGORY");
    }

    @Test
    void anUnqualifiedBudgetIsAPackageCeiling() throws Exception {
        AiCriteriaValidator.Applied applied = validator.apply(State.empty(),
                new Plan(Intent.CLARIFY, null, List.of("BUDGET_SCOPE"), null), catalog,
                AiRefinementHints.read("ngân sách 20 triệu", catalog, List.of()));

        assertThat(applied.state().required().maxBudgetVnd()).isEqualTo("20000000");
        assertThat(applied.state().clarificationSlots()).isEmpty();
    }

    @Test
    void aDroppedPlanValueRaisesThatFieldsQuestion() throws Exception {
        State partial = apply(State.empty(), """
                {"set":{"required.platforms":["TIKTOK","FAKEBOOK"],"required.maxBudgetVnd":"8.000.000"}}
                """, List.of());
        assertThat(partial.required().platforms()).containsExactly("TIKTOK");
        // Vietnamese thousands separators are read, not dropped.
        assertThat(partial.required().maxBudgetVnd()).isEqualTo("8000000");
        assertThat(partial.clarificationSlots()).containsExactly("PLATFORM");

        State nothing = apply(State.empty(), """
                {"set":{"required.platforms":["FAKEBOOK"],"required.minFollowers":"khoảng 3 vạn"}}
                """, List.of());
        assertThat(nothing.required().platforms()).isNull();
        assertThat(nothing.required().minFollowers()).isNull();
        assertThat(nothing.clarificationSlots()).containsExactlyInAnyOrder("PLATFORM", "FOLLOWERS");
    }

    @Test
    void aCampaignTotalIsAskedAboutInsteadOfBecomingAPackageCeiling() throws Exception {
        AiCriteriaValidator.Applied applied = validator.apply(State.empty(),
                new Plan(Intent.SEARCH, null, List.of(), null), catalog,
                AiRefinementHints.read("tổng ngân sách chiến dịch 60 triệu cho 5 KOL", catalog, List.of()));

        assertThat(applied.state().required().maxBudgetVnd()).isNull();
        assertThat(applied.state().clarificationSlots()).containsExactly("BUDGET_SCOPE");
    }

    @Test
    void aVietnameseCategoryWordFillsTheSlugThePlannerLeftOut() throws Exception {
        AiCriteriaValidator.Applied applied = validator.apply(State.empty(),
                new Plan(Intent.CLARIFY, null, List.of("CATEGORY", "BUDGET_SCOPE"), null), catalog,
                AiRefinementHints.read("thời trang TikTok 5-10 triệu", catalog, List.of()));

        Criteria required = applied.state().required();
        assertThat(required.categorySlug()).isEqualTo("fashion");
        assertThat(required.minBudgetVnd()).isEqualTo("5000000");
        assertThat(required.maxBudgetVnd()).isEqualTo("10000000");
        assertThat(applied.state().clarificationSlots()).isEmpty();
    }

    @Test
    void namesTheFailedCheckInTheServerLog(CapturedOutput output) throws Exception {
        assertThatThrownBy(() -> validator.apply(State.empty(), new Plan(Intent.SEARCH, null, List.of(),
                new ToolCall("create_booking_draft", json.createObjectNode())), catalog))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("AI_SERVICE_BAD_RESPONSE"));
        assertThat(output).contains("ai_plan_rejected reason=tool_not_registered");
    }

    private State searchState() throws Exception {
        return apply(State.empty(), """
                {"set":{"required.categorySlug":"beauty","required.platforms":["TIKTOK"],
                "required.minFollowers":50000,"required.maxFollowers":200000,"required.maxBudgetVnd":"8000000"}}
                """, List.of());
    }

    private State apply(State prior, String delta, List<String> slots) throws Exception {
        return validator.apply(prior, new Plan(Intent.SEARCH, json.readValue(delta, Delta.class), slots, null), catalog)
                .state();
    }
}
