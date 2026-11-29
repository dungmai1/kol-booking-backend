package kolbooking.datn.ai.service;

import kolbooking.datn.ai.dto.AiKolMatch;
import kolbooking.datn.ai.dto.KolRecommendationPlatform;
import kolbooking.datn.ai.dto.RecommendationExplanation;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import kolbooking.datn.ai.service.KolRecommendationRanker.Candidate;
import kolbooking.datn.ai.service.KolRecommendationRanker.Ranked;
import kolbooking.datn.booking.domain.BookingStatus;
import kolbooking.datn.booking.repository.BookingRepository;
import kolbooking.datn.kol.domain.KolProfile;
import kolbooking.datn.kol.dto.KolAiQuery;
import kolbooking.datn.kol.repository.KolAiReadRepository;
import kolbooking.datn.kol.repository.KolAiReadRepository.ChannelRow;
import kolbooking.datn.kol.repository.KolAiReadRepository.PackageRow;
import kolbooking.datn.kol.repository.KolAiReadRepository.Row;
import kolbooking.datn.kol.repository.KolProfileRepository;
import kolbooking.datn.kol.service.KolAiSpecification;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class AiKolSearchService {
    public static final int DEFAULT_LIMIT = 10;
    public static final int MAX_LIMIT = 20;
    public static final String RANKING_SCOPE_SCORE_V1 = "SCORE_V1";

    /**
     * The id sweep that feeds the ranker: deterministic public-quality order, with the ranker doing
     * the actual fit ordering afterwards.
     */
    private static final Sort ID_SWEEP_ORDER = Sort.by(
            Sort.Order.desc("avgRating"), Sort.Order.desc("reviewCount"), Sort.Order.asc("id"));

    private final KolProfileRepository kolProfiles;
    private final KolAiReadRepository readRepository;
    private final BookingRepository bookings;
    private final KolRecommendationRanker ranker;
    private final MeterRegistry metrics;

    public record Result(List<AiKolMatch> matches, boolean hasMore, String rankingScope) {}

    /**
     * Required criteria are hard filters applied in SQL. Preferred criteria never filter; they are
     * scored by the ranker. Nothing is widened when the matched set is empty.
     */
    @Transactional(readOnly = true)
    public Result search(KolAiQuery query, int limit) {
        Timer.Sample sql = Timer.start(metrics);
        int size = normalizeLimit(limit);
        List<Long> ids = kolProfiles
                .findAll(KolAiSpecification.matches(query.required()), PageRequest.of(0, size + 1, ID_SWEEP_ORDER))
                .getContent().stream().map(KolProfile::getId).toList();
        boolean hasMore = ids.size() > size;
        List<Long> pageIds = hasMore ? ids.subList(0, size) : ids;
        if (pageIds.isEmpty()) return new Result(List.of(), false, RANKING_SCOPE_SCORE_V1);

        // Dereference: profiles that stopped being APPROVED/ACTIVE between the id query and this
        // read are dropped; the ranker also drops a match whose hard evidence row is gone.
        Map<Long, Row> rows = readRepository.load(pageIds);
        Map<Long, List<ChannelRow>> channels = readRepository.channels(pageIds);
        Map<Long, List<PackageRow>> packages = readRepository.packages(pageIds);
        Map<Long, List<String>> categories = readRepository.categorySlugs(pageIds);
        Map<Long, Long> completed = completedBookings(pageIds);
        sql.stop(Timer.builder("ai.search.sql").publishPercentiles(0.5, 0.95).register(metrics));

        List<Candidate> candidates = new ArrayList<>();
        for (Long kolId : pageIds) {
            Row row = rows.get(kolId);
            if (row == null) continue;
            candidates.add(new Candidate(row, channels.getOrDefault(kolId, List.of()),
                    packages.getOrDefault(kolId, List.of()), categories.getOrDefault(kolId, List.of()),
                    completed.getOrDefault(kolId, 0L)));
        }

        List<AiKolMatch> matches = ranker.rank(candidates, query).stream().map(this::toMatch).toList();
        return new Result(matches, hasMore, RANKING_SCOPE_SCORE_V1);
    }

    public static int normalizeLimit(int limit) {
        return limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
    }

    private AiKolMatch toMatch(Ranked ranked) {
        Candidate candidate = ranked.candidate();
        ChannelRow evidenceChannel = ranked.channel();
        PackageRow evidencePricing = ranked.pricing();

        List<KolRecommendationPlatform> platforms = new ArrayList<>();
        if (evidenceChannel != null) platforms.add(toPlatform(evidenceChannel));
        candidate.channels().stream()
                .filter(channel -> evidenceChannel == null || !channel.id().equals(evidenceChannel.id()))
                .sorted((a, b) -> a.platform().compareTo(b.platform()))
                .forEach(channel -> platforms.add(toPlatform(channel)));

        Integer score = ranked.score();
        Double coverage = ranked.coverage() == null ? null
                : BigDecimal.valueOf(ranked.coverage()).setScale(4, RoundingMode.HALF_UP).doubleValue();
        RecommendationExplanation explanation = new RecommendationExplanation(
                KolRecommendationRanker.SCORE_VERSION, score, coverage, ranked.tied(),
                ranked.reasonCodes(), ranked.missingSignals(), ranked.reason());

        return new AiKolMatch(
                candidate.row().kolId(),
                candidate.row().slug(),
                candidate.row().displayName(),
                candidate.row().avatarUrl(),
                candidate.categories(),
                platforms,
                toLong(candidate.row().minPrice()),
                candidate.row().avgRating() == null ? null : candidate.row().avgRating().doubleValue(),
                candidate.completedBookings(),
                score,
                ranked.reason(),
                evidenceChannel == null ? null : new AiKolMatch.MatchedChannel(evidenceChannel.id(),
                        evidenceChannel.platform().toLowerCase(Locale.ROOT), evidenceChannel.url(),
                        evidenceChannel.followers(), engagementRatio(evidenceChannel.engagementRate()),
                        evidenceChannel.verified()),
                evidencePricing == null ? null : new AiKolMatch.MatchedPackage(evidencePricing.id(),
                        evidencePricing.type(), evidencePricing.platform(), evidencePricing.price()),
                coverage,
                explanation
        );
    }

    private static KolRecommendationPlatform toPlatform(ChannelRow channel) {
        return new KolRecommendationPlatform(channel.platform().toLowerCase(Locale.ROOT), channel.url(),
                toInt(channel.followers()), engagementRatio(channel.engagementRate()), null);
    }

    private Map<Long, Long> completedBookings(List<Long> kolIds) {
        return bookings.countByKolProfileIdsAndStatuses(kolIds, EnumSet.of(BookingStatus.COMPLETED)).stream()
                .collect(Collectors.toMap(row -> ((Number) row[0]).longValue(), row -> ((Number) row[1]).longValue(),
                        Long::sum));
    }

    private static Integer toInt(long value) {
        return value > Integer.MAX_VALUE ? null : (int) value;
    }

    private static Long toLong(BigDecimal value) {
        return value == null ? null : value.setScale(0, RoundingMode.HALF_UP).longValue();
    }

    private static Double engagementRatio(BigDecimal value) {
        if (value == null) return null;
        BigDecimal ratio = value.compareTo(BigDecimal.ONE) > 0
                ? value.divide(BigDecimal.valueOf(100), 4, RoundingMode.HALF_UP)
                : value;
        return ratio.doubleValue();
    }
}
