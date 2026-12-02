package kolbooking.datn.ai.service;

import kolbooking.datn.ai.dto.AiKolMatch;
import kolbooking.datn.ai.dto.KolRecommendationPlatform;
import kolbooking.datn.ai.dto.RecommendationExplanation;
import kolbooking.datn.ai.service.KolRecommendationRanker.Candidate;
import kolbooking.datn.ai.service.KolRecommendationRanker.Ranked;
import kolbooking.datn.kol.repository.KolAiReadRepository.ChannelRow;
import kolbooking.datn.kol.repository.KolAiReadRepository.PackageRow;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Builds the public match DTO from a ranked candidate; shared by search and comparison columns. */
@Component
public class AiKolMatchAssembler {

    public AiKolMatch toMatch(Ranked ranked) {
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
                        evidencePricing.type(), evidencePricing.platform().toLowerCase(Locale.ROOT),
                        evidencePricing.price()),
                coverage,
                explanation
        );
    }

    public static KolRecommendationPlatform toPlatform(ChannelRow channel) {
        return new KolRecommendationPlatform(channel.platform().toLowerCase(Locale.ROOT), channel.url(),
                toInt(channel.followers()), engagementRatio(channel.engagementRate()), null);
    }

    public static Integer toInt(long value) {
        return value > Integer.MAX_VALUE ? null : (int) value;
    }

    public static Long toLong(BigDecimal value) {
        return value == null ? null : value.setScale(0, RoundingMode.HALF_UP).longValue();
    }

    public static Double engagementRatio(BigDecimal value) {
        if (value == null) return null;
        BigDecimal ratio = value.compareTo(BigDecimal.ONE) > 0
                ? value.divide(BigDecimal.valueOf(100), 4, RoundingMode.HALF_UP)
                : value;
        return ratio.doubleValue();
    }
}
