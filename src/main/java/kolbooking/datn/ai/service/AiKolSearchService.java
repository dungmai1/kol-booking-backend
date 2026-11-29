package kolbooking.datn.ai.service;

import kolbooking.datn.ai.dto.AiKolMatch;
import kolbooking.datn.ai.dto.KolRecommendationPlatform;
import kolbooking.datn.booking.domain.BookingStatus;
import kolbooking.datn.booking.repository.BookingRepository;
import kolbooking.datn.kol.domain.KolProfile;
import kolbooking.datn.kol.dto.KolAiCriteria;
import kolbooking.datn.kol.repository.KolAiReadRepository;
import kolbooking.datn.kol.repository.KolAiReadRepository.ChannelRow;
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
    /** Phase 2 has no ranker: the order is deterministic over the matched set, not a fitted score. */
    public static final String RANKING_SCOPE_MATCH_ONLY = "MATCH_ONLY";

    private static final Sort STABLE_ORDER = Sort.by(
            Sort.Order.desc("avgRating"), Sort.Order.desc("reviewCount"), Sort.Order.asc("id"));

    private final KolProfileRepository kolProfiles;
    private final KolAiReadRepository readRepository;
    private final BookingRepository bookings;

    public record Result(List<AiKolMatch> matches, boolean hasMore, String rankingScope) {}

    /**
     * Applies every criterion as a hard filter. No relaxation: when nothing matches, the result is
     * empty rather than a widened query.
     */
    @Transactional(readOnly = true)
    public Result search(KolAiCriteria criteria, int limit) {
        int size = normalizeLimit(limit);
        List<Long> ids = kolProfiles
                .findAll(KolAiSpecification.matches(criteria), PageRequest.of(0, size + 1, STABLE_ORDER))
                .getContent().stream().map(KolProfile::getId).toList();
        boolean hasMore = ids.size() > size;
        List<Long> pageIds = hasMore ? ids.subList(0, size) : ids;
        if (pageIds.isEmpty()) return new Result(List.of(), false, RANKING_SCOPE_MATCH_ONLY);

        // Dereference: a profile that stopped being APPROVED/ACTIVE between the id query and this
        // read is dropped, and so is a match whose evidence row no longer satisfies the criteria.
        Map<Long, Row> rows = readRepository.load(pageIds, criteria);
        Map<Long, List<ChannelRow>> channels = readRepository.channels(pageIds);
        Map<Long, List<String>> categories = readRepository.categorySlugs(pageIds);
        Map<Long, Long> completed = completedBookings(pageIds);

        List<AiKolMatch> matches = new ArrayList<>();
        for (Long kolId : pageIds) {
            Row row = rows.get(kolId);
            if (row == null) continue;
            if (criteria.hasChannelConstraint() && row.matchedChannel() == null) continue;
            if (criteria.hasPackageConstraint() && row.matchedPackage() == null) continue;
            matches.add(toMatch(row, channels.getOrDefault(kolId, List.of()),
                    categories.getOrDefault(kolId, List.of()),
                    completed.getOrDefault(kolId, 0L), criteria));
        }
        return new Result(matches, hasMore, RANKING_SCOPE_MATCH_ONLY);
    }

    public static int normalizeLimit(int limit) {
        return limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
    }

    private AiKolMatch toMatch(Row row, List<ChannelRow> channels, List<String> categories,
                               long completedBookings, KolAiCriteria criteria) {
        // Evidence exists only for constraints the user actually set; a browse query must not
        // claim a channel or package was matched when it was not part of the criteria.
        ChannelRow matched = criteria.hasChannelConstraint() ? row.matchedChannel() : null;
        var matchedPackage = criteria.hasPackageConstraint() ? row.matchedPackage() : null;
        List<KolRecommendationPlatform> platforms = new ArrayList<>();
        if (matched != null) platforms.add(toPlatform(matched));
        channels.stream()
                .filter(channel -> matched == null || !channel.id().equals(matched.id()))
                .sorted((a, b) -> a.platform().compareTo(b.platform()))
                .forEach(channel -> platforms.add(toPlatform(channel)));

        return new AiKolMatch(
                row.kolId(),
                row.slug(),
                row.displayName(),
                row.avatarUrl(),
                categories,
                platforms,
                toLong(row.minPrice()),
                row.avgRating() == null ? null : row.avgRating().doubleValue(),
                completedBookings,
                null,
                reason(matched, matchedPackage, categories, criteria),
                matched == null ? null : new AiKolMatch.MatchedChannel(matched.id(),
                        matched.platform().toLowerCase(Locale.ROOT), matched.url(),
                        matched.followers(), engagementRatio(matched.engagementRate()), matched.verified()),
                matchedPackage == null ? null : new AiKolMatch.MatchedPackage(matchedPackage.id(),
                        matchedPackage.type(), matchedPackage.platform(), matchedPackage.price())
        );
    }

    private static KolRecommendationPlatform toPlatform(ChannelRow channel) {
        return new KolRecommendationPlatform(channel.platform().toLowerCase(Locale.ROOT), channel.url(),
                toInt(channel.followers()), engagementRatio(channel.engagementRate()), null);
    }

    private static String reason(ChannelRow matched, KolAiReadRepository.PackageRow matchedPackage,
                                 List<String> categories, KolAiCriteria criteria) {
        List<String> evidence = new ArrayList<>();
        if (criteria.categorySlug() != null) evidence.add("danh mục " + criteria.categorySlug());
        if (matched != null) {
            evidence.add("kênh " + matched.platform() + " " + matched.followers() + " follower");
        }
        if (matchedPackage != null) {
            evidence.add("gói " + matchedPackage.type() + " "
                    + matchedPackage.price().stripTrailingZeros().toPlainString() + " VND");
        }
        if (criteria.city() != null) evidence.add("thành phố " + criteria.city());
        if (criteria.country() != null) evidence.add("quốc gia " + criteria.country());
        if (criteria.gender() != null) evidence.add("giới tính " + criteria.gender().name());
        if (evidence.isEmpty()) {
            return categories.isEmpty()
                    ? "Hồ sơ đang hoạt động, chưa có tiêu chí cụ thể."
                    : "Hồ sơ đang hoạt động trong danh mục " + String.join(", ", categories) + ".";
        }
        return "Khớp " + String.join("; ", evidence) + ".";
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
