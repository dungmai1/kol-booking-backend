package kolbooking.datn.ai.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * One AI search match. The evidence rows are the concrete channel and package rows that satisfied
 * the criteria; {@code matchScore} stays null until the Phase 3 ranker exists.
 */
public record AiKolMatch(
        Long kolId,
        String slug,
        String displayName,
        String avatarUrl,
        List<String> categories,
        List<KolRecommendationPlatform> platforms,
        Long priceFrom,
        Double rating,
        Long completedBookingCount,
        Integer matchScore,
        String reason,
        MatchedChannel matchedChannel,
        MatchedPackage matchedPackage
) {
    public record MatchedChannel(Long channelId, String platform, String profileUrl, long followers,
                                 Double engagementRate, boolean verified) {}

    public record MatchedPackage(Long packageId, String type, String platform, BigDecimal price) {}
}
