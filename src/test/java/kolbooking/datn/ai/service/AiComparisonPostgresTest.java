package kolbooking.datn.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import kolbooking.datn.ai.dto.AiComparisonResponse;
import kolbooking.datn.ai.dto.AiComparisonRow;
import kolbooking.datn.auth.security.AppUserPrincipal;
import kolbooking.datn.common.exception.BusinessException;
import kolbooking.datn.kol.repository.KolAiReadRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

@SpringBootTest
@Transactional
@EnabledIfEnvironmentVariable(named = "AI_PHASE1_DISPOSABLE_DB", matches = "true")
class AiComparisonPostgresTest {
    @Autowired AiComparisonService comparison;
    @Autowired JdbcClient db;
    @Autowired ObjectMapper json;
    @MockitoSpyBean KolAiReadRepository readRepository;

    @AfterEach void clearPrincipal() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void rejectsMalformedIdListsAndUnknownFields() {
        signIn(seedBrand());
        assertInvalid("{\"kolIds\":[1,1]}");
        assertInvalid("{\"kolIds\":[1]}");
        assertInvalid("{\"kolIds\":[1,2,3,4,5]}");
        assertInvalid("{\"kolIds\":[1,-2]}");
        assertInvalid("{\"kolIds\":[1,2],\"limit\":5}");
        assertInvalid("{\"kolIds\":[1,2],\"criteria\":{\"brandId\":1}}");
        assertInvalid("{\"kolIds\":[1,2],\"criteria\":{\"serviceType\":\"PODCAST\"}}");
    }

    @Test
    void unknownInactiveOrUnapprovedIdsReturnTheSameGenericNotFound() {
        signIn(seedBrand());
        long visible = kol("ACTIVE", "APPROVED", "TIKTOK", 100_000L, "4.5", 10);
        long otherVisible = kol("ACTIVE", "APPROVED", "TIKTOK", 100_000L, "4.0", 5);
        long inactive = kol("INACTIVE", "APPROVED", "TIKTOK", 100_000L, "4.0", 5);
        long unapproved = kol("ACTIVE", "PENDING_REVIEW", "TIKTOK", 100_000L, "4.0", 5);

        String unknownMessage = expectNotFound("{\"kolIds\":[" + visible + ",999999999]}");
        assertThat(expectNotFound("{\"kolIds\":[" + visible + "," + inactive + "]}")).isEqualTo(unknownMessage);
        assertThat(expectNotFound("{\"kolIds\":[" + visible + "," + unapproved + "]}")).isEqualTo(unknownMessage);
        assertThat(unknownMessage).isEqualTo("Không tìm thấy KOL.");
        assertThat(comparison.compare(body("{\"kolIds\":[" + otherVisible + "," + visible + "]}")).columns())
                .hasSize(2);
    }

    @Test
    void revalidatesEligibilityAfterTheProfileOrOwnerChanges() {
        signIn(seedBrand());
        long first = kol("ACTIVE", "APPROVED", "TIKTOK", 100_000L, "4.5", 10);
        long second = kol("ACTIVE", "APPROVED", "TIKTOK", 120_000L, "4.0", 5);

        assertThat(comparison.compare(body(ids(first, second))).columns()).hasSize(2);

        db.sql("UPDATE app_user SET status = 'INACTIVE' WHERE id = (SELECT user_id FROM kol_profile WHERE id = ?)")
                .param(second).update();
        expectNotFound(ids(first, second));
    }

    @Test
    void buildsRowsWithUnitsAndMissingReasonsWithoutScoringWhenNoCriteria() {
        signIn(seedBrand());
        long rich = kol("ACTIVE", "APPROVED", "TIKTOK", 100_000L, "4.5", 10);
        packageFor(rich, "POST", "5000000");
        long sparse = kol("ACTIVE", "APPROVED", "YOUTUBE", 200_000L, "0", 0);

        AiComparisonResponse response = comparison.compare(body(ids(rich, sparse)));

        assertThat(response.columns()).hasSize(2);
        assertThat(response.columns()).allSatisfy(column -> {
            assertThat(column.matchScore()).isNull();
            assertThat(column.coverage()).isNull();
        });
        assertThat(response.rankingScope()).isNull();
        assertThat(json.valueToTree(response).has("rankingScope")).isFalse();
        assertThat(response.rows()).extracting(AiComparisonRow::key)
                .containsExactly("followers", "engagementRate", "priceFrom", "rating", "completedBookings");

        AiComparisonRow followers = row(response, "followers");
        assertThat(followers.comparable()).isTrue();
        assertThat(followers.bestKolId()).isEqualTo(sparse);
        assertThat(followers.cells()).extracting(cell -> cell.platform())
                .containsExactly("tiktok", "youtube");

        AiComparisonRow engagement = row(response, "engagementRate");
        assertThat(engagement.comparable()).isFalse();
        assertThat(engagement.bestKolId()).isNull();
        assertThat(engagement.note()).contains("nền tảng khác nhau");

        AiComparisonRow price = row(response, "priceFrom");
        assertThat(price.comparable()).isFalse();
        assertThat(price.cells().get(1).value()).isNull();
        assertThat(price.cells().get(1).reason()).isEqualTo("Chưa có gói dịch vụ");

        AiComparisonRow rating = row(response, "rating");
        assertThat(rating.cells().get(1).value()).isNull();
        assertThat(rating.cells().get(1).reason()).isEqualTo("Chưa có đánh giá");

        assertThat(response.missingFields()).contains("priceFrom", "rating");
    }

    @Test
    void scoresWithThePhaseThreeRankerWhenCriteriaAreProvided() {
        signIn(seedBrand());
        long affordable = kol("ACTIVE", "APPROVED", "TIKTOK", 100_000L, "4.5", 10);
        packageFor(affordable, "POST", "5000000");
        long expensive = kol("ACTIVE", "APPROVED", "TIKTOK", 120_000L, "4.0", 5);
        packageFor(expensive, "POST", "12000000");

        AiComparisonResponse response = comparison.compare(body("""
                {"kolIds":[%d,%d],"criteria":{"maxBudgetVnd":8000000}}
                """.formatted(affordable, expensive)));

        assertThat(response.rankingScope()).isEqualTo("SCORE_V1");
        assertThat(response.columns().get(0).matchScore()).isEqualTo(100);
        assertThat(response.columns().get(1).matchScore()).isZero();
        assertThat(response.columns()).allSatisfy(column -> {
            assertThat(column.platforms()).allSatisfy(platform -> assertThat(platform.platform()).isLowerCase());
            if (column.matchedChannel() != null) {
                assertThat(column.matchedChannel().platform()).isLowerCase();
            }
            if (column.matchedPackage() != null) {
                assertThat(column.matchedPackage().platform()).isLowerCase();
            }
        });
        assertThat(response.columns().get(0).matchedPackage().platform()).isEqualTo("tiktok");
        AiComparisonRow score = row(response, "matchScore");
        assertThat(score.comparable()).isTrue();
        assertThat(score.bestKolId()).isEqualTo(affordable);
        assertThat(score.cells().get(0).value()).isEqualByComparingTo("100");
        assertThat(score.cells().get(1).value()).isEqualByComparingTo("0");
    }

    @Test
    void readsEveryFactKindOnceForTheWholeBatch() {
        signIn(seedBrand());
        long first = kol("ACTIVE", "APPROVED", "TIKTOK", 100_000L, "4.5", 10);
        long second = kol("ACTIVE", "APPROVED", "TIKTOK", 110_000L, "4.4", 8);
        long third = kol("ACTIVE", "APPROVED", "TIKTOK", 120_000L, "4.3", 6);
        long fourth = kol("ACTIVE", "APPROVED", "TIKTOK", 130_000L, "4.2", 4);
        clearInvocations(readRepository);

        comparison.compare(body(ids(first, second, third, fourth)));

        verify(readRepository, times(1)).load(anyList());
        verify(readRepository, times(1)).channels(anyList());
        verify(readRepository, times(1)).packages(anyList());
        verify(readRepository, times(1)).categorySlugs(anyList());
    }

    private String expectNotFound(String request) {
        try {
            comparison.compare(body(request));
        } catch (BusinessException ex) {
            assertThat(ex.getStatus().value()).isEqualTo(404);
            assertThat(ex.getErrorCode()).isEqualTo("KOL_NOT_FOUND");
            return ex.getMessage();
        }
        throw new AssertionError("expected a not-found failure");
    }

    private void assertInvalid(String body) {
        assertThatThrownBy(() -> comparison.compare(body(body)))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getStatus().value()).isEqualTo(400);
                    assertThat(ex.getErrorCode()).isEqualTo("VALIDATION_FAILED");
                });
    }

    private static String ids(long... ids) {
        StringBuilder body = new StringBuilder("{\"kolIds\":[");
        for (int i = 0; i < ids.length; i++) {
            if (i > 0) body.append(",");
            body.append(ids[i]);
        }
        return body.append("]}").toString();
    }

    private static AiComparisonRow row(AiComparisonResponse response, String key) {
        return response.rows().stream().filter(row -> row.key().equals(key)).findFirst().orElseThrow();
    }

    private JsonNode body(String value) {
        try {
            return json.readTree(value);
        } catch (Exception ex) {
            throw new IllegalArgumentException(ex);
        }
    }

    private long seedBrand() {
        long userId = user("BRAND", "ACTIVE");
        db.sql("INSERT INTO brand_profile(user_id, company_name, status) VALUES (?, 'phase4-test', 'APPROVED')")
                .param(userId).update();
        return userId;
    }

    private long kol(String userStatus, String profileStatus, String platform, long followers,
                     String rating, int reviews) {
        long userId = user("KOL", userStatus);
        long kolId = db.sql("""
                INSERT INTO kol_profile(user_id, display_name, slug, city, country, status, avg_rating, review_count)
                VALUES (?, 'Phase 4 KOL', ?, 'Phase4', 'Việt Nam', ?, ?, ?) RETURNING id
                """).params(userId, "phase4-" + UUID.randomUUID(), profileStatus,
                new BigDecimal(rating), reviews).query(Long.class).single();
        db.sql("""
                INSERT INTO kol_social_channel(kol_profile_id, platform, url, follower_count, engagement_rate)
                VALUES (?, ?, 'https://example.invalid/phase4', ?, 2.50)
                """).params(kolId, platform, followers).update();
        return kolId;
    }

    private void packageFor(long kolId, String type, String price) {
        db.sql("""
                INSERT INTO kol_pricing_package(kol_profile_id, type, platform, price)
                VALUES (?, ?, 'TIKTOK', ?)
                """).params(kolId, type, new BigDecimal(price)).update();
    }

    private long user(String role, String status) {
        return db.sql("""
                INSERT INTO app_user(email, password_hash, role, status, email_verified)
                VALUES (?, '', ?, ?, true) RETURNING id
                """).param(UUID.randomUUID() + "@phase4.invalid").param(role).param(status)
                .query(Long.class).single();
    }

    private void signIn(long userId) {
        AppUserPrincipal principal = mock(AppUserPrincipal.class);
        when(principal.getUserId()).thenReturn(userId);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }
}
