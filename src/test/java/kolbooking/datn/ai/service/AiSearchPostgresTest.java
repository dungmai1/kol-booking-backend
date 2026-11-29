package kolbooking.datn.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import kolbooking.datn.ai.dto.AiSearchResponse;
import kolbooking.datn.auth.security.AppUserPrincipal;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.kol.domain.Gender;
import kolbooking.datn.kol.domain.Platform;
import kolbooking.datn.kol.domain.PricingPackageType;
import kolbooking.datn.kol.domain.KolProfile;
import kolbooking.datn.kol.dto.KolAiCriteria;
import kolbooking.datn.kol.dto.KolAiQuery;
import kolbooking.datn.kol.dto.KolSearchFilter;
import kolbooking.datn.kol.repository.KolAiReadRepository;
import kolbooking.datn.kol.repository.KolProfileRepository;
import kolbooking.datn.kol.service.KolSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@Transactional
@EnabledIfEnvironmentVariable(named = "AI_PHASE1_DISPOSABLE_DB", matches = "true")
class AiSearchPostgresTest {
    @Autowired AiKolSearchService search;
    @Autowired AiSearchService endpoint;
    @Autowired KolAiReadRepository readRepository;
    @Autowired KolProfileRepository kolProfiles;
    @Autowired JdbcClient db;
    @Autowired ObjectMapper json;

    @AfterEach void clearPrincipal() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void eligibilityRequiresApprovedProfileAndActiveOwnerAndIsRecheckedAtDereference() {
        String city = uniqueCity();
        long active = kol("ACTIVE", "APPROVED", city, "TIKTOK", 200_000L);
        kol("ACTIVE", "PENDING_REVIEW", city, "TIKTOK", 200_000L);
        long inactive = kol("INACTIVE", "APPROVED", city, "TIKTOK", 200_000L);

        var result = search.search(KolAiQuery.of(criteriaCity(city)), 10);
        assertThat(result.matches()).extracting(m -> m.kolId()).containsExactly(active);
        assertThat(result.matches().get(0).matchedChannel().platform()).isEqualTo("tiktok");
        assertThat(result.matches().get(0).matchScore()).isEqualTo(100);
        assertThat(result.matches().get(0).coverage()).isEqualTo(1.0);
        assertThat(result.matches().get(0).explanation().scoreVersion()).isEqualTo("v1");

        db.sql("UPDATE app_user SET status = 'INACTIVE' WHERE id = (SELECT user_id FROM kol_profile WHERE id = ?)")
                .param(active).update();
        assertThat(readRepository.load(List.of(active, inactive))).isEmpty();
    }

    @Test
    void platformAndFollowerRangeMustMatchTheSameChannelRow() {
        String city = uniqueCity();
        long split = kol("ACTIVE", "APPROVED", city, "TIKTOK", 5_000L);
        channel(split, "YOUTUBE", 500_000L);
        long tiktok = kol("ACTIVE", "APPROVED", city, "TIKTOK", 500_000L);
        long mixed = kol("ACTIVE", "APPROVED", city, "TIKTOK", 500_000L);
        channel(mixed, "YOUTUBE", 5_000L);

        var result = search.search(KolAiQuery.of(new KolAiCriteria(null, Set.of(Platform.TIKTOK), 100_000L, null,
                null, null, city, null, null, null)), 10);

        assertThat(result.matches()).extracting(m -> m.kolId()).containsExactlyInAnyOrder(tiktok, mixed);
        assertThat(result.matches()).allSatisfy(match -> {
            assertThat(match.matchedChannel().platform()).isEqualTo("tiktok");
            assertThat(match.matchedChannel().followers()).isGreaterThanOrEqualTo(100_000L);
        });
    }

    @Test
    void publicSearchSpecificationKeepsItsChannelSemantics() {
        String city = uniqueCity();
        long split = kol("ACTIVE", "APPROVED", city, "TIKTOK", 5_000L);
        channel(split, "YOUTUBE", 500_000L);
        long matching = kol("ACTIVE", "APPROVED", city, "TIKTOK", 500_000L);

        KolSearchFilter filter = new KolSearchFilter(null, null, Set.of(Platform.TIKTOK), 100_000L, null,
                null, null, city, null, null, null, null);
        assertThat(kolProfiles.findAll(KolSpecification.matches(filter)))
                .extracting(KolProfile::getId)
                .contains(matching)
                .doesNotContain(split);
    }

    @Test
    void budgetAndServiceTypeMustMatchTheSamePackageRow() {
        String city = uniqueCity();
        long expensiveVideo = kol("ACTIVE", "APPROVED", city, "TIKTOK", 100_000L);
        pricing(expensiveVideo, "POST", "5000000");
        pricing(expensiveVideo, "VIDEO", "20000000");
        long affordableVideo = kol("ACTIVE", "APPROVED", city, "TIKTOK", 100_000L);
        pricing(affordableVideo, "VIDEO", "8000000");

        var result = search.search(KolAiQuery.of(new KolAiCriteria(null, Set.of(), null, null, null,
                new BigDecimal("10000000"), city, null, null, PricingPackageType.VIDEO)), 10);

        assertThat(result.matches()).extracting(m -> m.kolId()).containsExactly(affordableVideo);
        assertThat(result.matches().get(0).matchedPackage().type()).isEqualTo("VIDEO");
        assertThat(result.matches().get(0).matchedPackage().price()).isEqualByComparingTo("8000000");
    }

    @Test
    void noMatchIsReturnedInsteadOfWideningTheCriteria() {
        String city = uniqueCity();
        kol("ACTIVE", "APPROVED", city, "TIKTOK", 5_000L);

        var result = search.search(KolAiQuery.of(new KolAiCriteria(null, Set.of(Platform.TIKTOK), 500_000L, null,
                null, null, city, null, Gender.FEMALE, null)), 10);

        assertThat(result.matches()).isEmpty();
        assertThat(result.hasMore()).isFalse();
    }

    @Test
    void appliesDefaultAndMaximumLimitWithStableOrder() {
        String city = uniqueCity();
        for (int i = 0; i < 25; i++) {
            kol("ACTIVE", "APPROVED", city, "TIKTOK", 100_000L);
        }

        var byDefault = search.search(KolAiQuery.of(criteriaCity(city)), 0);
        assertThat(byDefault.matches()).hasSize(10);
        assertThat(byDefault.hasMore()).isTrue();
        assertThat(byDefault.rankingScope()).isEqualTo(AiKolSearchService.RANKING_SCOPE_SCORE_V1);

        var small = search.search(KolAiQuery.of(criteriaCity(city)), 5);
        assertThat(small.matches()).hasSize(5);

        var capped = search.search(KolAiQuery.of(criteriaCity(city)), 50);
        assertThat(capped.matches()).hasSize(20);
        assertThat(capped.hasMore()).isTrue();

        var again = search.search(KolAiQuery.of(criteriaCity(city)), 0);
        assertThat(again.matches()).extracting(m -> m.kolId())
                .containsExactlyElementsOf(byDefault.matches().stream().map(m -> m.kolId()).toList());
    }

    @Test
    void endpointRequiresApprovedOwnedBrandAndEchoesCanonicalCriteria() {
        String city = uniqueCity();
        long active = kol("ACTIVE", "APPROVED", city, "TIKTOK", 200_000L);
        kol("ACTIVE", "PENDING_REVIEW", city, "TIKTOK", 200_000L);
        long brandUser = brand("APPROVED");
        signIn(brandUser);

        JsonNode body = body("""
                {"city":"%s","platforms":["tiktok"],"minFollowers":100000,"limit":5,
                 "goal":"AWARENESS","gender":null}
                """.formatted(city));
        AiSearchResponse response = endpoint.search(body);

        assertThat(response.matches()).extracting(m -> m.kolId()).containsExactly(active);
        assertThat(response.criteria().city()).isEqualTo(city);
        assertThat(response.criteria().platforms()).containsExactly("TIKTOK");
        assertThat(response.criteria().minFollowers()).isEqualTo("100000");
        assertThat(response.criteria().goal()).isEqualTo("AWARENESS");
        assertThat(response.rankingScope()).isEqualTo("SCORE_V1");
        assertThat(response.matches().get(0).matchScore()).isEqualTo(100);
        assertThat(response.matches().get(0).coverage()).isEqualTo(1.0);
        assertThat(response.matches().get(0).explanation().scoreVersion()).isEqualTo("v1");
    }

    @Test
    void endpointRejectsUnapprovedBrandUnknownFieldsAndInvalidValues() {
        long draft = brand("DRAFT");
        signIn(draft);
        assertThatThrownBy(() -> endpoint.search(body("{\"limit\":5}")))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getStatus().value()).isEqualTo(403);
                    assertThat(ex.getErrorCode()).isEqualTo("BRAND_PROFILE_NOT_APPROVED");
                });

        long approved = brand("APPROVED");
        signIn(approved);
        assertInvalid("{\"brandId\":1}");
        assertInvalid("{\"serviceType\":\"PODCAST\"}");
        assertInvalid("{\"minFollowers\":-1}");
        assertInvalid("{\"minBudgetVnd\":-1000}");
        assertInvalid("{\"minBudgetVnd\":100,\"maxBudgetVnd\":10}");
        assertInvalid("{\"categorySlug\":\"not-a-category\"}");
        assertInvalid("{\"preferred\":{\"brandId\":1}}");
        assertInvalid("{\"preferred\":{\"limit\":5}}");
        assertInvalid("{\"preferred\":{\"serviceType\":\"PODCAST\"}}");
        assertInvalid("{\"preferred\":{\"minBudgetVnd\":100,\"maxBudgetVnd\":10}}");
        assertInvalid("{\"preferred\":\"not-an-object\"}");
    }

    @Test
    void optionalPreferredBlockAddsScoringWithoutFilteringTheResults() {
        String city = uniqueCity();
        long inBudget = kol("ACTIVE", "APPROVED", city, "TIKTOK", 200_000L);
        pricing(inBudget, "POST", "5000000");
        long overBudget = kol("ACTIVE", "APPROVED", city, "TIKTOK", 200_000L);
        pricing(overBudget, "POST", "12000000");
        signIn(brand("APPROVED"));

        AiSearchResponse response = endpoint.search(body("""
                {"city":"%s","platforms":["tiktok"],"minFollowers":100000,"limit":10,
                 "preferred":{"maxBudgetVnd":8000000}}
                """.formatted(city)));

        assertThat(response.matches()).extracting(match -> match.kolId()).containsExactly(inBudget, overBudget);
        assertThat(response.matches().get(0).matchScore()).isEqualTo(100);
        assertThat(response.matches().get(0).explanation().reasonCodes()).contains("BUDGET_IN_RANGE");
        assertThat(response.matches().get(1).matchScore()).isEqualTo(22);
        assertThat(response.matches().get(1).explanation().reasonCodes()).contains("BUDGET_OUT_OF_RANGE");
    }

    @Test
    void preferredCriteriaScoreInsteadOfFilteringResults() {
        String city = uniqueCity();
        long matching = kol("ACTIVE", "APPROVED", city, "TIKTOK", 200_000L);
        pricing(matching, "POST", "5000000");
        long overBudget = kol("ACTIVE", "APPROVED", city, "TIKTOK", 200_000L);
        pricing(overBudget, "POST", "12000000");

        KolAiQuery query = new KolAiQuery(
                new KolAiCriteria(null, Set.of(Platform.TIKTOK), 100_000L, null, null, null, city, null, null, null),
                new KolAiCriteria(null, Set.of(), null, null, null, new BigDecimal("8000000"), null, null, null, null),
                null);
        var result = search.search(query, 10);

        assertThat(result.matches()).extracting(match -> match.kolId()).containsExactly(matching, overBudget);
        assertThat(result.matches().get(0).matchScore()).isEqualTo(100);
        assertThat(result.matches().get(0).explanation().reasonCodes()).contains("BUDGET_IN_RANGE");
        assertThat(result.matches().get(1).matchScore()).isEqualTo(22);
        assertThat(result.matches().get(1).explanation().reasonCodes()).contains("BUDGET_OUT_OF_RANGE");
        assertThat(result.matches().get(1).coverage()).isEqualTo(1.0);
    }

    @Test
    void budgetScoreNeedsOneOfferToSatisfyRangeAndServiceType() {
        String city = uniqueCity();
        long kolId = kol("ACTIVE", "APPROVED", city, "TIKTOK", 200_000L);
        pricing(kolId, "POST", "5000000");
        pricing(kolId, "VIDEO", "20000000");

        KolAiQuery query = new KolAiQuery(
                new KolAiCriteria(null, Set.of(Platform.TIKTOK), null, null, null, null, city, null, null, null),
                new KolAiCriteria(null, Set.of(), null, null, null, new BigDecimal("8000000"), null, null, null,
                        PricingPackageType.VIDEO),
                null);
        var match = search.search(query, 10).matches().get(0);

        assertThat(match.explanation().reasonCodes())
                .contains("BUDGET_OUT_OF_RANGE")
                .doesNotContain("BUDGET_IN_RANGE");
        assertThat(match.matchScore()).isEqualTo(0);
        assertThat(match.reason()).doesNotContain("VND trong ngân sách");
        assertThat(match.matchedPackage().price()).isEqualByComparingTo("5000000");
    }

    @Test
    void missingDataIsUnknownAndNeverScoredAsZero() {
        String city = uniqueCity();
        kol("ACTIVE", "APPROVED", city, "TIKTOK", 200_000L);

        KolAiQuery query = new KolAiQuery(
                new KolAiCriteria(null, Set.of(), null, null, null, null, city, null, null, null),
                new KolAiCriteria("beauty", Set.of(), null, null, null, null, null, null, null, null),
                null);
        var match = search.search(query, 10).matches().get(0);

        assertThat(match.matchScore()).isNull();
        assertThat(match.coverage()).isEqualTo(0.0);
        assertThat(match.explanation().missingSignals()).contains("CATEGORIES");
        assertThat(match.explanation().reasonCodes())
                .contains("SCORE_UNAVAILABLE")
                .doesNotContain("CATEGORY_MATCH");
        assertThat(match.reason()).isNotBlank();
    }

    @Test
    void identicalInputsProduceIdenticalScoresTiesAndOrder() {
        String city = uniqueCity();
        long first = kol("ACTIVE", "APPROVED", city, "TIKTOK", 150_000L);
        pricing(first, "POST", "6000000");
        long second = kol("ACTIVE", "APPROVED", city, "TIKTOK", 150_000L);
        pricing(second, "POST", "6000000");

        KolAiQuery query = new KolAiQuery(
                new KolAiCriteria(null, Set.of(Platform.TIKTOK), 100_000L, null, null, null, city, null, null, null),
                new KolAiCriteria(null, Set.of(), null, null, null, new BigDecimal("8000000"), null, null, null, null),
                null);
        var once = search.search(query, 10);
        var twice = search.search(query, 10);

        assertThat(once.matches()).extracting(match -> match.kolId()).containsExactly(first, second);
        assertThat(twice.matches()).extracting(match -> match.kolId()).containsExactly(first, second);
        assertThat(once.matches()).allSatisfy(match -> {
            assertThat(match.matchScore()).isEqualTo(100);
            assertThat(match.explanation().tied()).isTrue();
        });
        assertThat(twice.matches().stream().map(match -> match.reason()).toList())
                .containsExactlyElementsOf(once.matches().stream().map(match -> match.reason()).toList());
    }

    private void assertInvalid(String body) {
        assertThatThrownBy(() -> endpoint.search(body(body)))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getStatus().value()).isEqualTo(400);
                    assertThat(ex.getErrorCode()).isEqualTo("VALIDATION_FAILED");
                });
    }

    private KolAiCriteria criteriaCity(String city) {
        return new KolAiCriteria(null, Set.of(Platform.TIKTOK), 100_000L, null, null, null, city, null, null, null);
    }

    private JsonNode body(String value) {
        try {
            return json.readTree(value);
        } catch (Exception ex) {
            throw new IllegalArgumentException(ex);
        }
    }

    private static String uniqueCity() {
        return "Phase2-" + UUID.randomUUID();
    }

    private long brand(String status) {
        long userId = user("BRAND", "ACTIVE");
        db.sql("INSERT INTO brand_profile(user_id, company_name, status) VALUES (?, 'phase2-test', ?)")
                .params(userId, status).update();
        return userId;
    }

    private long kol(String userStatus, String profileStatus, String city, String platform, long followers) {
        long userId = user("KOL", userStatus);
        long kolId = db.sql("""
                INSERT INTO kol_profile(user_id, display_name, slug, city, country, status)
                VALUES (?, 'Phase 2 KOL', ?, ?, 'Việt Nam', ?) RETURNING id
                """).params(userId, "phase2-" + UUID.randomUUID(), city, profileStatus)
                .query(Long.class).single();
        channel(kolId, platform, followers);
        return kolId;
    }

    private long user(String role, String status) {
        return db.sql("""
                INSERT INTO app_user(email, password_hash, role, status, email_verified)
                VALUES (?, '', ?, ?, true) RETURNING id
                """).param(UUID.randomUUID() + "@phase2.invalid").param(role).param(status)
                .query(Long.class).single();
    }

    private void channel(long kolId, String platform, long followers) {
        db.sql("""
                INSERT INTO kol_social_channel(kol_profile_id, platform, url, follower_count)
                VALUES (?, ?, 'https://example.invalid/phase2', ?)
                """).params(kolId, platform, followers).update();
    }

    private void pricing(long kolId, String type, String price) {
        db.sql("""
                INSERT INTO kol_pricing_package(kol_profile_id, type, platform, price)
                VALUES (?, ?, 'TIKTOK', ?)
                """).params(kolId, type, new BigDecimal(price)).update();
    }

    private void signIn(long userId) {
        AppUserPrincipal principal = mock(AppUserPrincipal.class);
        when(principal.getUserId()).thenReturn(userId);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }
}
