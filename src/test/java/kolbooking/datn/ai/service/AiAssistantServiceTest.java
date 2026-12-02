package kolbooking.datn.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import kolbooking.datn.ai.client.AiPlannerClient;
import kolbooking.datn.ai.dto.AiChatRequest;
import kolbooking.datn.ai.dto.AiPlanning.*;
import kolbooking.datn.ai.repository.AiConversationRepository;
import kolbooking.datn.ai.tool.AiToolRegistry;
import kolbooking.datn.ai.tool.KolComparisonTool;
import kolbooking.datn.ai.tool.KolSearchTool;
import kolbooking.datn.auth.security.AppUserPrincipal;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.common.repository.CategoryRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.List;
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
                resolver, search, comparisons, categories, false, 1, false, new SimpleMeterRegistry());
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
                false, new SimpleMeterRegistry());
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
                false, new SimpleMeterRegistry());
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
}
