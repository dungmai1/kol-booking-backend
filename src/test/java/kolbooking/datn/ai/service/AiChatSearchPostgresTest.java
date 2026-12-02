package kolbooking.datn.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import kolbooking.datn.ai.client.AiPlannerClient;
import kolbooking.datn.ai.dto.AiChatRequest;
import kolbooking.datn.ai.dto.AiChatResponse;
import kolbooking.datn.ai.dto.AiPlanning.Delta;
import kolbooking.datn.ai.dto.AiPlanning.Intent;
import kolbooking.datn.ai.dto.AiPlanning.Plan;
import kolbooking.datn.ai.dto.AiPlanning.Request;
import kolbooking.datn.ai.dto.AiPlanning.ToolCall;
import kolbooking.datn.auth.security.AppUserPrincipal;
import kolbooking.datn.common.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.mockito.ArgumentCaptor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = "app.ai-assistant.structured-fallback-enabled=true")
@Transactional
@EnabledIfEnvironmentVariable(named = "AI_PHASE1_DISPOSABLE_DB", matches = "true")
class AiChatSearchPostgresTest {
    @Autowired AiAssistantService assistant;
    @Autowired JdbcClient db;
    @Autowired ObjectMapper json;
    @MockitoBean AiPlannerClient planner;

    @AfterEach void clearPrincipal() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void toolCallReturnsRealMatchesAndLegacyItemsKeepThePinnedShape() throws Exception {
        String city = uniqueCity();
        long kolId = seedKol(city);
        signIn(seedBrand());

        when(planner.plan(any())).thenReturn(new Plan(Intent.SEARCH,
                new Delta(Map.of("required.city", json.getNodeFactory().textNode(city),
                        "required.platforms", json.readTree("[\"TIKTOK\"]"),
                        "preferred.maxBudgetVnd", json.getNodeFactory().textNode("8000000")), List.of()),
                List.of(), new ToolCall("search_kols", json.readTree("{\"limit\":5}"))));

        AiChatResponse response = assistant.chat(new AiChatRequest(null, "Tìm KOL TikTok ở " + city, 2));

        assertThat(response.intent()).isEqualTo("SEARCH");
        assertThat(response.recommendations()).hasSize(1);
        assertThat(response.recommendations().get(0).kolId()).isEqualTo(kolId);
        assertThat(response.recommendations().get(0).displayName()).isNotBlank();
        assertThat(response.recommendations().get(0).matchScore()).isEqualTo(100);
        assertThat(response.recommendations().get(0).reason()).isNotBlank();
        assertThat(response.result().matches()).hasSize(1);
        assertThat(response.result().matches().get(0).matchScore()).isEqualTo(100);
        assertThat(response.result().matches().get(0).coverage()).isEqualTo(1.0);
        assertThat(response.result().matches().get(0).matchedChannel().platform()).isEqualTo("tiktok");
        assertThat(response.result().matches().get(0).explanation().scoreVersion()).isEqualTo("v1");
        assertThat(response.result().matches().get(0).explanation().reasonCodes()).contains("BUDGET_IN_RANGE");
        assertThat(response.result().hasMore()).isFalse();
        assertThat(response.result().rankingScope()).isEqualTo("SCORE_V1");

        JsonNode legacy = json.valueToTree(response).get("recommendations").get(0);
        assertThat(legacy.hasNonNull("kolId")).isTrue();
        assertThat(legacy.hasNonNull("displayName")).isTrue();
        assertThat(legacy.hasNonNull("matchScore")).isTrue();
        assertThat(legacy.get("reason").isTextual()).isTrue();
        assertThat(response.recommendations().get(0).reasonCodes()).contains("BUDGET_IN_RANGE");
    }

    @Test
    void compareToolAndImplicitCompareUseTheRevalidatedShortlist() throws Exception {
        String city = uniqueCity();
        long first = seedKol(city);
        long second = seedKol(city);
        signIn(seedBrand());

        when(planner.plan(any())).thenReturn(
                new Plan(Intent.SEARCH,
                        new Delta(Map.of("required.city", json.getNodeFactory().textNode(city)), List.of()),
                        List.of(), null),
                new Plan(Intent.COMPARE, null, List.of(),
                        new ToolCall("compare_kols", json.readTree("{\"kolIds\":[" + first + "," + second + "]}"))),
                new Plan(Intent.COMPARE, null, List.of(), null),
                new Plan(Intent.COMPARE, null, List.of(),
                        new ToolCall("compare_kols", json.readTree("{\"kolIds\":[" + first + ",999999999]}"))));

        AiChatResponse searched = assistant.chat(new AiChatRequest(null, "Tìm KOL ở " + city, 2));
        assertThat(searched.recommendations()).hasSize(2);

        AiChatResponse tool = assistant.chat(new AiChatRequest(searched.conversationId(), "So sánh hai KOL này", 2));
        assertThat(tool.intent()).isEqualTo("COMPARE");
        assertThat(tool.comparison()).isNotNull();
        assertThat(tool.comparison().columns()).extracting(column -> column.kolId())
                .containsExactly(first, second);
        assertThat(tool.comparison().rankingScope()).isEqualTo("SCORE_V1");

        AiChatResponse implicit = assistant.chat(new AiChatRequest(searched.conversationId(), "So sánh giúp mình", 2));
        assertThat(implicit.comparison()).isNotNull();
        assertThat(implicit.comparison().columns()).hasSize(2);

        AiChatResponse unknown = assistant.chat(new AiChatRequest(searched.conversationId(), "So sánh KOL lạ", 2));
        assertThat(unknown.comparison()).isNull();
        assertThat(unknown.needClarification()).isTrue();

        ArgumentCaptor<Request> requests = ArgumentCaptor.forClass(Request.class);
        verify(planner, times(4)).plan(requests.capture());
        assertThat(requests.getAllValues()).allSatisfy(request ->
                assertThat(request.state().selectedIds()).isEmpty());
    }

    @Test
    void plannerOutageFallsBackToTheSameEngineOnSavedCriteria() throws Exception {
        String city = uniqueCity();
        long kolId = seedKol(city);
        signIn(seedBrand());

        when(planner.plan(any())).thenReturn(new Plan(Intent.SEARCH,
                new Delta(Map.of("required.city", json.getNodeFactory().textNode(city)), List.of()),
                List.of(), null));
        AiChatResponse first = assistant.chat(new AiChatRequest(null, "Tìm KOL ở " + city, 2));
        assertThat(first.recommendations()).extracting(item -> item.kolId()).containsExactly(kolId);

        when(planner.plan(any())).thenThrow(new BusinessException("down", "AI_SERVICE_UNAVAILABLE",
                HttpStatus.BAD_GATEWAY));
        AiChatResponse fallback = assistant.chat(new AiChatRequest(first.conversationId(), "Tiếp tục", 2));

        assertThat(fallback.intent()).isEqualTo("SEARCH");
        assertThat(fallback.result().structuredFallbackAvailable()).isTrue();
        assertThat(fallback.result().matches()).extracting(match -> match.kolId()).containsExactly(kolId);
        assertThat(fallback.recommendations()).extracting(item -> item.kolId()).containsExactly(kolId);
        assertThat(fallback.result().matches().get(0).matchScore()).isNull();
        assertThat(fallback.result().matches().get(0).explanation().reasonCodes()).contains("SCORE_UNAVAILABLE");
        assertThat(fallback.result().matches().get(0).explanation().reason()).contains("Chưa đủ tiêu chí");
        assertThat(fallback.recommendations().get(0).matchScore()).isZero();
        assertThat(fallback.recommendations().get(0).reasonCodes()).contains("SCORE_UNAVAILABLE");
        verify(planner, times(2)).plan(any());
    }

    private static String uniqueCity() {
        return "Phase2Chat-" + UUID.randomUUID();
    }

    private long seedBrand() {
        long userId = db.sql("""
                INSERT INTO app_user(email, password_hash, role, status, email_verified)
                VALUES (?, '', 'BRAND', 'ACTIVE', true) RETURNING id
                """).param(UUID.randomUUID() + "@phase2.invalid").query(Long.class).single();
        db.sql("INSERT INTO brand_profile(user_id, company_name, status) VALUES (?, 'phase2-chat', 'APPROVED')")
                .param(userId).update();
        return userId;
    }

    private long seedKol(String city) {
        long userId = db.sql("""
                INSERT INTO app_user(email, password_hash, role, status, email_verified)
                VALUES (?, '', 'KOL', 'ACTIVE', true) RETURNING id
                """).param(UUID.randomUUID() + "@phase2.invalid").query(Long.class).single();
        long kolId = db.sql("""
                INSERT INTO kol_profile(user_id, display_name, slug, city, country, status)
                VALUES (?, 'Phase 2 Chat KOL', ?, ?, 'Việt Nam', 'APPROVED') RETURNING id
                """).params(userId, "phase2-chat-" + UUID.randomUUID(), city).query(Long.class).single();
        db.sql("""
                INSERT INTO kol_social_channel(kol_profile_id, platform, url, follower_count)
                VALUES (?, 'TIKTOK', 'https://example.invalid/phase2', 200000)
                """).param(kolId).update();
        db.sql("""
                INSERT INTO kol_pricing_package(kol_profile_id, type, platform, price)
                VALUES (?, 'POST', 'TIKTOK', 5000000)
                """).param(kolId).update();
        return kolId;
    }

    private void signIn(long userId) {
        AppUserPrincipal principal = mock(AppUserPrincipal.class);
        when(principal.getUserId()).thenReturn(userId);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }
}
