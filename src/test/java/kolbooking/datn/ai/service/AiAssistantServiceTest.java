package kolbooking.datn.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import kolbooking.datn.ai.client.AiPlannerClient;
import kolbooking.datn.ai.dto.AiChatRequest;
import kolbooking.datn.ai.dto.AiComparisonResponse;
import kolbooking.datn.ai.dto.AiPlanning.*;
import kolbooking.datn.ai.repository.AiConversationRepository;
import kolbooking.datn.ai.tool.AiToolRegistry;
import kolbooking.datn.ai.tool.KolComparisonTool;
import kolbooking.datn.ai.tool.KolSearchTool;
import kolbooking.datn.auth.security.AppUserPrincipal;
import kolbooking.datn.common.domain.Category;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.common.repository.CategoryRepository;
import kolbooking.datn.kol.dto.KolAiCriteria;
import kolbooking.datn.kol.dto.KolAiQuery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiAssistantServiceTest {
    private final AiPlannerClient planner = mock(AiPlannerClient.class);
    private final CategoryRepository categories = mock(CategoryRepository.class);
    private final AiConversationService conversations = mock(AiConversationService.class);
    private final AiCriteriaResolver resolver = mock(AiCriteriaResolver.class);
    private final AiKolSearchService search = mock(AiKolSearchService.class);
    private final AiComparisonService comparisons = mock(AiComparisonService.class);
    private final AiCriteriaValidator validator =
            new AiCriteriaValidator(new AiToolRegistry(new KolSearchTool(), new KolComparisonTool(new ObjectMapper())));
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    @BeforeEach void authenticate() {
        AppUserPrincipal principal = mock(AppUserPrincipal.class);
        when(principal.getUserId()).thenReturn(42L);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @AfterEach void clearPrincipal() { SecurityContextHolder.clearContext(); }

    @Test
    void unapprovedBrandDoesNotTouchConversationOrPlanner() {
        AiConversationRepository store = mock(AiConversationRepository.class);
        when(store.lockApprovedBrand(42)).thenReturn(Optional.empty());
        var service = new AiAssistantService(new AiConversationService(store, json), planner,
                new AiCriteriaValidator(new AiToolRegistry(new KolSearchTool(), new KolComparisonTool(new ObjectMapper()))),
                resolver, search, comparisons, categories, false, 1, false, true, new SimpleMeterRegistry());
        assertThatThrownBy(() -> service.chat(new AiChatRequest(UUID.randomUUID().toString(), "TikTok", null)))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getStatus().value()).isEqualTo(403);
                    assertThat(ex.getErrorCode()).isEqualTo("BRAND_PROFILE_NOT_APPROVED");
                });
        verify(store).lockApprovedBrand(42);
        verifyNoMoreInteractions(store);
        verifyNoInteractions(planner, categories);
    }

    @Test
    void plannerOutageIsReportedWhenStructuredFallbackIsDisabled() {
        UUID id = UUID.randomUUID();
        var service = new AiAssistantService(conversations, planner, validator, resolver, search, comparisons, categories, false, 1,
                false, true, new SimpleMeterRegistry());
        when(conversations.begin(null, 42)).thenReturn(
                new AiConversationService.Turn(id, UUID.randomUUID(), 5, 42, 0, State.empty(), true));
        when(categories.findAll(any(Pageable.class))).thenReturn(Page.empty());
        when(planner.plan(any())).thenThrow(new BusinessException("down", "AI_SERVICE_UNAVAILABLE",
                HttpStatus.BAD_GATEWAY));

        assertThatThrownBy(() -> service.chat(new AiChatRequest(null, "Tìm KOL", null)))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("AI_SERVICE_UNAVAILABLE"));
        verify(conversations).abandon(any());
        verifyNoInteractions(search);
    }

    @Test
    void legacyKeepsEnvelopeAndV2OptsInToValidatedState() {
        UUID id = UUID.randomUUID();
        var service = new AiAssistantService(conversations, planner, validator, resolver, search, comparisons, categories, false, 1,
                false, true, new SimpleMeterRegistry());
        when(conversations.begin(null, 42)).thenReturn(new AiConversationService.Turn(id, UUID.randomUUID(), 5, 42, 0,
                State.empty(), true));
        when(categories.findAll(any(Pageable.class))).thenReturn(Page.empty());
        when(planner.plan(any())).thenReturn(new Plan(Intent.CLARIFY, null, List.of("PLATFORM"), null));
        Instant expires = Instant.parse("2026-07-01T00:00:00Z");
        when(conversations.complete(any(), any())).thenReturn(expires);

        var legacy = json.valueToTree(service.chat(new AiChatRequest(null, "Tìm KOL", null)));
        assertThat(legacy.has("result")).isFalse();
        assertThat(legacy.has("comparison")).isFalse();
        assertThat(legacy.get("recommendations").isEmpty()).isTrue();
        assertThat(legacy.get("needClarification").booleanValue()).isTrue();
        var v2 = service.chat(new AiChatRequest(null, "Tìm KOL", 2));
        assertThat(v2.conversationId()).isEqualTo(id.toString());
        assertThat(v2.expiresAt()).isEqualTo(expires);
        assertThat(v2.result().criteriaState().clarificationSlots()).containsExactly("PLATFORM");
    }

    @Test
    void refinementAfterResultsSearchesInsteadOfAskingTheSameQuestion() {
        UUID id = UUID.randomUUID();
        when(conversations.begin(id.toString(), 42)).thenReturn(
                new AiConversationService.Turn(id, UUID.randomUUID(), 5, 42, 1, searchState(List.of("11", "12")), false));
        when(categories.findAll(any(Pageable.class))).thenReturn(Page.empty());
        when(planner.plan(any())).thenReturn(new Plan(Intent.CLARIFY, null, List.of("FOLLOWERS"), null));
        when(resolver.fromState(any())).thenReturn(KolAiQuery.of(KolAiCriteria.empty()));
        when(search.search(any(), anyInt())).thenReturn(new AiKolSearchService.Result(List.of(), false, "SCORE_V1"));
        when(conversations.complete(any(), any())).thenReturn(Instant.parse("2026-07-01T00:00:00Z"));

        var response = service().chat(new AiChatRequest(id.toString(), "dưới 300k follower", 2));

        assertThat(response.intent()).isEqualTo("SEARCH");
        assertThat(response.needClarification()).isFalse();
        assertThat(response.result().criteriaState().required().minFollowers()).isEqualTo("50000");
        assertThat(response.result().criteriaState().required().maxFollowers()).isEqualTo("300000");
        verify(search).search(any(), anyInt());
    }

    @Test
    void aBareRangeAnswersTheQuestionThatWasPending() {
        UUID id = UUID.randomUUID();
        State prior = new State(Criteria.empty(), Criteria.empty(), List.of("BUDGET"), List.of("11"), Map.of());
        when(conversations.begin(id.toString(), 42)).thenReturn(
                new AiConversationService.Turn(id, UUID.randomUUID(), 5, 42, 1, prior, false));
        when(categories.findAll(any(Pageable.class))).thenReturn(Page.empty());
        when(planner.plan(any())).thenReturn(new Plan(Intent.CLARIFY, null, List.of("BUDGET"), null));
        when(resolver.fromState(any())).thenReturn(KolAiQuery.of(KolAiCriteria.empty()));
        when(search.search(any(), anyInt())).thenReturn(new AiKolSearchService.Result(List.of(), false, "SCORE_V1"));
        when(conversations.complete(any(), any())).thenReturn(Instant.parse("2026-07-01T00:00:00Z"));

        var response = service().chat(new AiChatRequest(id.toString(), "300k đến 500k", 2));

        assertThat(response.intent()).isEqualTo("SEARCH");
        PublicCriteria required = response.result().criteriaState().required();
        assertThat(required.minBudgetVnd()).isEqualTo("300000");
        assertThat(required.maxBudgetVnd()).isEqualTo("500000");
        assertThat(required.minFollowers()).isNull();
        assertThat(required.maxFollowers()).isNull();
    }

    @Test
    void topicSwitchDoesNotInheritTheOldCriteria() throws Exception {
        UUID id = UUID.randomUUID();
        when(conversations.begin(id.toString(), 42)).thenReturn(
                new AiConversationService.Turn(id, UUID.randomUUID(), 5, 42, 1, searchState(List.of()), false));
        when(categories.findAll(any(Pageable.class))).thenReturn(Page.empty());
        Delta clear = json.readValue("""
                {"set":{},"clear":["required.categorySlug","required.platforms",
                "required.minFollowers","required.maxFollowers"]}
                """, Delta.class);
        when(planner.plan(any())).thenReturn(new Plan(Intent.CLARIFY, clear,
                List.of("CATEGORY", "BUDGET_SCOPE", "LOCATION"), null));
        when(conversations.complete(any(), any())).thenReturn(Instant.parse("2026-07-01T00:00:00Z"));

        var response = service().chat(new AiChatRequest(id.toString(),
                "Tôi muốn tăng nhận diện thương hiệu cho sản phẩm sữa, ngân sách 20 triệu, khu vực Hà Nội", 2));

        PublicCriteria required = response.result().criteriaState().required();
        assertThat(required.categorySlug()).isNull();
        assertThat(required.platforms()).isNull();
        assertThat(required.minFollowers()).isNull();
        assertThat(required.maxBudgetVnd()).isEqualTo("20000000");
        assertThat(required.city()).isEqualTo("Hà Nội");
        assertThat(response.intent()).isEqualTo("CLARIFY");
        assertThat(response.clarificationQuestions()).containsExactly("Bạn muốn tìm KOL thuộc danh mục nào?");
        verifyNoInteractions(search);
    }

    @Test
    void comparesTheShortlistWhenThePlannerAsksWhichKol() {
        UUID id = UUID.randomUUID();
        when(conversations.begin(id.toString(), 42)).thenReturn(
                new AiConversationService.Turn(id, UUID.randomUUID(), 5, 42, 1, searchState(List.of("11", "12")), false));
        when(categories.findAll(any(Pageable.class))).thenReturn(Page.empty());
        when(planner.plan(any())).thenReturn(new Plan(Intent.COMPARE, null, List.of("KOL_REFERENCE"), null));
        when(resolver.fromState(any())).thenReturn(KolAiQuery.of(KolAiCriteria.empty()));
        AiComparisonResponse comparison = new AiComparisonResponse(List.of(), List.of(), List.of(), null);
        when(comparisons.compare(anyList(), any())).thenReturn(comparison);
        when(conversations.complete(any(), any())).thenReturn(Instant.parse("2026-07-01T00:00:00Z"));

        var response = service().chat(new AiChatRequest(id.toString(), "so sánh hai KOL này", 2));

        assertThat(response.comparison()).isSameAs(comparison);
        assertThat(response.intent()).isEqualTo("COMPARE");
        assertThat(response.needClarification()).isFalse();
        verify(comparisons).compare(eq(List.of(11L, 12L)), any());
    }

    @Test
    void comparesTheKolIdsTheMessageNames() {
        UUID id = UUID.randomUUID();
        when(conversations.begin(id.toString(), 42)).thenReturn(
                new AiConversationService.Turn(id, UUID.randomUUID(), 5, 42, 1, searchState(List.of()), false));
        when(categories.findAll(any(Pageable.class))).thenReturn(Page.empty());
        when(planner.plan(any())).thenReturn(new Plan(Intent.COMPARE, null, List.of("KOL_REFERENCE"), null));
        when(resolver.fromState(any())).thenReturn(KolAiQuery.of(KolAiCriteria.empty()));
        when(comparisons.compare(anyList(), any())).thenReturn(new AiComparisonResponse(List.of(), List.of(), List.of(), null));
        when(conversations.complete(any(), any())).thenReturn(Instant.parse("2026-07-01T00:00:00Z"));

        var response = service().chat(new AiChatRequest(id.toString(), "so sánh KOL 44 và 73", 2));

        assertThat(response.intent()).isEqualTo("COMPARE");
        verify(comparisons).compare(eq(List.of(44L, 73L)), any());
    }

    @Test
    void refinementHintsCanBeSwitchedOffWithoutACodeChange() {
        UUID id = UUID.randomUUID();
        when(conversations.begin(id.toString(), 42)).thenReturn(
                new AiConversationService.Turn(id, UUID.randomUUID(), 5, 42, 1, searchState(List.of()), false));
        when(categories.findAll(any(Pageable.class))).thenReturn(Page.empty());
        when(planner.plan(any())).thenReturn(new Plan(Intent.CLARIFY, null, List.of("FOLLOWERS"), null));
        when(conversations.complete(any(), any())).thenReturn(Instant.parse("2026-07-01T00:00:00Z"));

        var service = new AiAssistantService(conversations, planner, validator, resolver, search, comparisons,
                categories, false, 1, false, false, new SimpleMeterRegistry());
        var response = service.chat(new AiChatRequest(id.toString(), "dưới 300k follower", 2));

        assertThat(response.intent()).isEqualTo("CLARIFY");
        assertThat(response.needClarification()).isTrue();
        assertThat(response.result().criteriaState().required().maxFollowers()).isEqualTo("200000");
        verifyNoInteractions(search);
    }

    private AiAssistantService service() {
        return new AiAssistantService(conversations, planner, validator, resolver, search, comparisons, categories,
                false, 1, false, true, new SimpleMeterRegistry());
    }

    private static State searchState(List<String> shortlist) {
        return new State(new Criteria("beauty", List.of("TIKTOK"), 50000L, 200000L, null, "8000000",
                null, null, null, null, null), Criteria.empty(), List.of(), shortlist, Map.of());
    }
}
