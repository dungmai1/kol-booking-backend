package kolbooking.datn.ai.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import kolbooking.datn.kol.domain.Platform;
import kolbooking.datn.kol.dto.KolAiCriteria;
import kolbooking.datn.kol.dto.KolAiQuery;
import kolbooking.datn.kol.repository.KolAiReadRepository.ChannelRow;
import kolbooking.datn.kol.repository.KolAiReadRepository.PackageRow;
import kolbooking.datn.kol.repository.KolAiReadRepository.Row;
import kolbooking.datn.ai.service.KolRecommendationRanker.Candidate;
import kolbooking.datn.ai.service.KolRecommendationRanker.Ranked;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

class KolRecommendationRankerTest {
    private static final KolRecommendationRanker DEFAULT_RANKER =
            new KolRecommendationRanker(false, false, false, false, new SimpleMeterRegistry());

    @Test
    void exactMatchScoresHundredAndIdenticalMatchesTie() {
        KolAiQuery query = new KolAiQuery(
                new KolAiCriteria("beauty", Set.of(Platform.TIKTOK), 100_000L, null, null,
                        new BigDecimal("8000000"), null, null, null, null),
                KolAiCriteria.empty(), null);
        Candidate first = candidate(1, List.of(channel(11, "TIKTOK", 200_000L)),
                List.of(pricing(21, "POST", "5000000")), List.of("beauty"), 0);
        Candidate second = candidate(2, List.of(channel(12, "TIKTOK", 200_000L)),
                List.of(pricing(22, "POST", "5000000")), List.of("beauty"), 0);

        List<Ranked> ranked = DEFAULT_RANKER.rank(List.of(first, second), query);

        assertThat(ranked).hasSize(2);
        assertThat(ranked).allSatisfy(match -> {
            assertThat(match.score()).isEqualTo(100);
            assertThat(match.coverage()).isEqualTo(1.0);
            assertThat(match.tied()).isTrue();
            assertThat(match.reasonCodes()).contains("CATEGORY_MATCH", "BUDGET_IN_RANGE",
                    "PLATFORM_MATCH", "FOLLOWERS_IN_RANGE", "SAME_FIT");
        });
        assertThat(ranked).extracting(match -> match.candidate().row().kolId()).containsExactly(1L, 2L);
    }

    @Test
    void softMismatchLowersTheScoreWithoutClaimingAMatch() {
        KolAiQuery query = new KolAiQuery(
                new KolAiCriteria(null, Set.of(Platform.TIKTOK), null, null, null, null, null, null, null, null),
                new KolAiCriteria(null, Set.of(), null, null, null, new BigDecimal("8000000"), null, null, null, null),
                null);
        Candidate candidate = candidate(1, List.of(channel(11, "TIKTOK", 200_000L)),
                List.of(pricing(21, "POST", "12000000")), List.of(), 0);

        Ranked match = DEFAULT_RANKER.rank(List.of(candidate), query).get(0);

        assertThat(match.score()).isEqualTo(0);
        assertThat(match.coverage()).isEqualTo(1.0);
        assertThat(match.reasonCodes()).contains("PLATFORM_MISMATCH", "BUDGET_OUT_OF_RANGE")
                .doesNotContain("BUDGET_IN_RANGE", "PLATFORM_MATCH");
        assertThat(match.reason()).isNotBlank();
    }

    @Test
    void disabledSignalIsNotApplicableWhileActiveSignalWithoutDataIsUnknown() {
        KolAiQuery query = new KolAiQuery(KolAiCriteria.empty(),
                new KolAiCriteria(null, Set.of(), 100_000L, null, null, null, null, null, null, null), null);

        Candidate withChannel = candidate(1, List.of(channel(11, "TIKTOK", 200_000L)), List.of(), List.of(), 0);
        assertThat(DEFAULT_RANKER.rank(List.of(withChannel), query).get(0).score()).isEqualTo(100);
        assertThat(DEFAULT_RANKER.rank(List.of(withChannel), query).get(0).coverage()).isEqualTo(1.0);

        Candidate withoutChannel = candidate(2, List.of(), List.of(), List.of(), 0);
        Ranked missing = DEFAULT_RANKER.rank(List.of(withoutChannel), query).get(0);
        assertThat(missing.score()).isNull();
        assertThat(missing.coverage()).isEqualTo(0.0);
        assertThat(missing.missingSignals()).contains("CHANNELS");
        assertThat(missing.reasonCodes()).contains("SCORE_UNAVAILABLE");
    }

    @Test
    void zeroSampleRatingIsMissingNotAZeroMetric() {
        KolRecommendationRanker ratingOn = new KolRecommendationRanker(false, true, false, false, new SimpleMeterRegistry());
        KolAiQuery query = new KolAiQuery(KolAiCriteria.empty(),
                new KolAiCriteria(null, Set.of(), 100_000L, null, null, null, null, null, null, null), null);
        Candidate zeroReviews = new Candidate(new Row(1L, "kol-1", "KOL 1", null,
                new BigDecimal("4.50"), 0, new BigDecimal("5000000")),
                List.of(channel(11, "TIKTOK", 200_000L)), List.of(), List.of(), 0);

        Ranked match = ratingOn.rank(List.of(zeroReviews), query).get(0);

        assertThat(match.score()).isEqualTo(50);
        assertThat(match.coverage()).isEqualTo(0.5);
        assertThat(match.missingSignals()).contains("RATING");
        assertThat(match.reasonCodes()).contains("FOLLOWERS_IN_RANGE").doesNotContain("RATING_SCORED");

        assertThat(DEFAULT_RANKER.rank(List.of(zeroReviews), query).get(0).score()).isEqualTo(100);
    }

    @Test
    void noScorableSignalMeansNoScore() {
        KolAiQuery query = new KolAiQuery(
                new KolAiCriteria(null, Set.of(), null, null, null, null, "Hà Nội", null, null, null),
                KolAiCriteria.empty(), null);
        Candidate candidate = candidate(1, List.of(channel(11, "TIKTOK", 200_000L)), List.of(), List.of(), 0);

        Ranked match = DEFAULT_RANKER.rank(List.of(candidate), query).get(0);

        assertThat(match.score()).isNull();
        assertThat(match.coverage()).isNull();
        assertThat(match.reasonCodes()).contains("SCORE_UNAVAILABLE");
    }

    @Test
    void platformGapNamesTheMissingPieceInsteadOfDenyingAMatchedChannel() {
        KolAiQuery query = new KolAiQuery(
                new KolAiCriteria(null, Set.of(Platform.TIKTOK), 100_000L, null, null, null, null, null, null, null),
                new KolAiCriteria(null, Set.of(), null, null, null, new BigDecimal("8000000"), null, null, null, null),
                null);
        Candidate candidate = candidate(1, List.of(channel(11, "TIKTOK", 126_000L)),
                List.of(pricing(21, "POST", "12000000")), List.of(), 0);

        Ranked match = DEFAULT_RANKER.rank(List.of(candidate), query).get(0);

        assertThat(match.reason()).contains("kênh TIKTOK 126000 follower");
        assertThat(match.reason()).doesNotContain("chưa có kênh");
        assertThat(match.reason()).contains("chưa có gói TIKTOK");
        assertThat(match.reasonCodes()).contains("PLATFORM_MISMATCH", "BUDGET_OUT_OF_RANGE")
                .doesNotContain("PLATFORM_MATCH");
    }

    @Test
    void matchingPlatformWithoutBudgetConstraintHasNoContradictoryGap() {
        KolAiQuery query = new KolAiQuery(
                new KolAiCriteria(null, Set.of(Platform.TIKTOK), 100_000L, null, null, null, null, null, null, null),
                KolAiCriteria.empty(), null);
        Candidate candidate = candidate(1, List.of(channel(11, "TIKTOK", 126_000L)), List.of(), List.of(), 0);

        Ranked match = DEFAULT_RANKER.rank(List.of(candidate), query).get(0);

        assertThat(match.score()).isEqualTo(100);
        assertThat(match.reason()).doesNotContain("Chưa khớp");
        assertThat(match.reasonCodes()).contains("PLATFORM_MATCH").doesNotContain("PLATFORM_MISMATCH");
    }

    @Test
    void partialPlatformOnlyNamesThePlatformsThatAreActuallyMissing() {
        KolAiQuery query = new KolAiQuery(KolAiCriteria.empty(),
                new KolAiCriteria(null, Set.of(Platform.TIKTOK, Platform.YOUTUBE), null, null, null, null,
                        null, null, null, null),
                null);
        Candidate candidate = candidate(1, List.of(channel(11, "TIKTOK", 126_000L)), List.of(), List.of(), 0);

        Ranked match = DEFAULT_RANKER.rank(List.of(candidate), query).get(0);

        assertThat(match.reason()).contains("chưa có kênh YOUTUBE");
        assertThat(match.reason()).doesNotContain("chưa có kênh TIKTOK");
        assertThat(match.reasonCodes()).contains("PLATFORM_PARTIAL");
    }

    @Test
    void evidencePrefersSoftTupleThenLowestPriceThenStableIds() {
        KolAiQuery query = new KolAiQuery(
                new KolAiCriteria(null, Set.of(Platform.TIKTOK), null, null, null, null, null, null, null, null),
                new KolAiCriteria(null, Set.of(), 100_000L, null, null, null, null, null, null, null), null);
        Candidate candidate = candidate(1,
                List.of(channel(1, "TIKTOK", 50_000L), channel(2, "TIKTOK", 200_000L)),
                List.of(pricing(9, "POST", "3000000"), pricing(8, "POST", "3000000"),
                        pricing(10, "POST", "7000000")),
                List.of(), 0);

        Ranked match = DEFAULT_RANKER.rank(List.of(candidate), query).get(0);

        assertThat(match.channel().id()).isEqualTo(2L);
        assertThat(match.pricing().id()).isEqualTo(8L);
        assertThat(match.score()).isEqualTo(100);
    }

    private static Candidate candidate(long id, List<ChannelRow> channels, List<PackageRow> packages,
                                       List<String> categories, long completed) {
        Row row = new Row(id, "kol-" + id, "KOL " + id, null, new BigDecimal("4.50"), 10,
                new BigDecimal("5000000"));
        return new Candidate(row, channels, packages, categories, completed);
    }

    private static ChannelRow channel(long id, String platform, long followers) {
        return new ChannelRow(id, platform, "https://example.invalid/" + id, "kol" + id, followers,
                new BigDecimal("2.50"), true);
    }

    private static PackageRow pricing(long id, String type, String price) {
        return new PackageRow(id, type, "TIKTOK", new BigDecimal(price));
    }
}
