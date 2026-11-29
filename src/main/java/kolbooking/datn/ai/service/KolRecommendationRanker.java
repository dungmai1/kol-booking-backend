package kolbooking.datn.ai.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import kolbooking.datn.kol.domain.Platform;
import kolbooking.datn.kol.domain.PricingPackageType;
import kolbooking.datn.kol.dto.KolAiCriteria;
import kolbooking.datn.kol.dto.KolAiQuery;
import kolbooking.datn.kol.repository.KolAiReadRepository.ChannelRow;
import kolbooking.datn.kol.repository.KolAiReadRepository.PackageRow;
import kolbooking.datn.kol.repository.KolAiReadRepository.Row;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Deterministic criteria-fit ranker, weight version v1. Hard filtering already happened in SQL;
 * this class scores every criterion it has real evidence for (required ones are satisfied by the
 * filter, preferred ones are the differentiator), explains each match from reason codes and
 * evidence rows, and orders results without inventing differences.
 *
 * <p>Signals whose provenance is not clean yet (engagement unit, backfilled ratings, completed
 * history, goal fit) are disabled by default and only join the score when their flag is on.</p>
 */
@Component
public class KolRecommendationRanker {
    public static final String SCORE_VERSION = "v1";

    public static final int WEIGHT_CATEGORY = 25;
    public static final int WEIGHT_BUDGET = 20;
    public static final int WEIGHT_PLATFORM = 15;
    public static final int WEIGHT_FOLLOWERS = 10;
    public static final int WEIGHT_ENGAGEMENT = 10;
    public static final int WEIGHT_RATING = 10;
    public static final int WEIGHT_COMPLETED = 5;
    public static final int WEIGHT_GOAL = 5;

    public static final String CATEGORY_MATCH = "CATEGORY_MATCH";
    public static final String CATEGORY_MISMATCH = "CATEGORY_MISMATCH";
    public static final String BUDGET_IN_RANGE = "BUDGET_IN_RANGE";
    public static final String BUDGET_OUT_OF_RANGE = "BUDGET_OUT_OF_RANGE";
    public static final String PLATFORM_MATCH = "PLATFORM_MATCH";
    public static final String PLATFORM_PARTIAL = "PLATFORM_PARTIAL";
    public static final String PLATFORM_MISMATCH = "PLATFORM_MISMATCH";
    public static final String FOLLOWERS_IN_RANGE = "FOLLOWERS_IN_RANGE";
    public static final String FOLLOWERS_OUT_OF_RANGE = "FOLLOWERS_OUT_OF_RANGE";
    public static final String ENGAGEMENT_SCORED = "ENGAGEMENT_SCORED";
    public static final String RATING_SCORED = "RATING_SCORED";
    public static final String COMPLETED_HISTORY_SCORED = "COMPLETED_HISTORY_SCORED";
    public static final String GOAL_FIT_SCORED = "GOAL_FIT_SCORED";
    public static final String SAME_FIT = "SAME_FIT";
    public static final String SCORE_UNAVAILABLE = "SCORE_UNAVAILABLE";

    public static final String MISSING_CATEGORIES = "CATEGORIES";
    public static final String MISSING_PRICING = "PRICING";
    public static final String MISSING_CHANNELS = "CHANNELS";
    public static final String MISSING_ENGAGEMENT = "ENGAGEMENT";
    public static final String MISSING_RATING = "RATING";

    /** Provisional and not benchmarked: full marks at 5% engagement, clamped; only used when the flag is on. */
    private static final double ENGAGEMENT_TARGET = 0.05;
    /** Provisional and not benchmarked: full marks at ten completed bookings; only used when the flag is on. */
    private static final int COMPLETED_TARGET = 10;
    private static final Map<String, Set<Platform>> GOAL_PLATFORMS = Map.of(
            "AWARENESS", Set.of(Platform.YOUTUBE, Platform.TIKTOK),
            "ENGAGEMENT", Set.of(Platform.INSTAGRAM, Platform.TIKTOK),
            "CONSIDERATION", Set.of(Platform.YOUTUBE, Platform.INSTAGRAM),
            "CONVERSION", Set.of(Platform.TIKTOK, Platform.FACEBOOK));

    private static final Comparator<Evaluation> ORDER = Comparator
            .comparing(Evaluation::score, Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(Evaluation::coverage, Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(evaluation -> evaluation.candidate().row().kolId());

    private final boolean engagementEnabled;
    private final boolean ratingEnabled;
    private final boolean completedHistoryEnabled;
    private final boolean goalFitEnabled;
    private final MeterRegistry metrics;

    public KolRecommendationRanker(
            @Value("${app.ai-assistant.ranking.engagement-enabled:false}") boolean engagementEnabled,
            @Value("${app.ai-assistant.ranking.rating-enabled:false}") boolean ratingEnabled,
            @Value("${app.ai-assistant.ranking.completed-history-enabled:false}") boolean completedHistoryEnabled,
            @Value("${app.ai-assistant.ranking.goal-fit-enabled:false}") boolean goalFitEnabled,
            MeterRegistry metrics) {
        this.engagementEnabled = engagementEnabled;
        this.ratingEnabled = ratingEnabled;
        this.completedHistoryEnabled = completedHistoryEnabled;
        this.goalFitEnabled = goalFitEnabled;
        this.metrics = metrics;
    }

    public record Candidate(Row row, List<ChannelRow> channels, List<PackageRow> packages,
                            List<String> categories, long completedBookings) {}

    public record Ranked(Candidate candidate, Integer score, Double coverage, boolean tied,
                         List<String> reasonCodes, List<String> missingSignals, String reason,
                         ChannelRow channel, PackageRow pricing) {}

    private record FollowerBounds(Long min, Long max) {
        boolean contains(long followers) {
            return (min == null || followers >= min) && (max == null || followers <= max);
        }
    }

    private record Budget(BigDecimal min, BigDecimal max, PricingPackageType type) {
        boolean active() {
            return min != null || max != null || type != null;
        }

        boolean matches(PackageRow pricing) {
            if (pricing.price() == null) return false;
            if (min != null && pricing.price().compareTo(min) < 0) return false;
            if (max != null && pricing.price().compareTo(max) > 0) return false;
            return type == null || type.name().equalsIgnoreCase(pricing.type());
        }
    }

    private record Evidence(ChannelRow channel, PackageRow pricing) {}

    private record Pair(ChannelRow channel, PackageRow pricing, boolean soft) {}

    private record Evaluation(Candidate candidate, ChannelRow channel, PackageRow pricing, Integer score,
                              Double coverage, List<String> reasonCodes, List<String> missing,
                              List<String> evidenceFacts, List<String> gapFacts) {}

    public List<Ranked> rank(List<Candidate> candidates, KolAiQuery query) {
        Timer.Sample evaluateSample = Timer.start(metrics);
        List<Evaluation> evaluations = new ArrayList<>();
        for (Candidate candidate : candidates) {
            Evaluation evaluation = evaluate(candidate, query);
            if (evaluation != null) evaluations.add(evaluation);
        }
        evaluations.sort(ORDER);
        evaluateSample.stop(Timer.builder("ai.rank.evaluate").publishPercentiles(0.5, 0.95).register(metrics));

        Timer.Sample renderSample = Timer.start(metrics);
        Map<String, Long> tieCounts = evaluations.stream().collect(Collectors.groupingBy(
                evaluation -> evaluation.score() + "/" + evaluation.coverage(), Collectors.counting()));

        List<Ranked> ranked = new ArrayList<>();
        for (Evaluation evaluation : evaluations) {
            long ties = tieCounts.get(evaluation.score() + "/" + evaluation.coverage());
            boolean tied = ties > 1;
            List<String> codes = new ArrayList<>(evaluation.reasonCodes());
            if (tied) codes.add(SAME_FIT);
            ranked.add(new Ranked(evaluation.candidate(), evaluation.score(), evaluation.coverage(), tied,
                    List.copyOf(codes), List.copyOf(evaluation.missing()),
                    render(evaluation, ties), evaluation.channel(), evaluation.pricing()));
        }
        renderSample.stop(Timer.builder("ai.rank.render").publishPercentiles(0.5, 0.95).register(metrics));
        return ranked;
    }

    private Evaluation evaluate(Candidate candidate, KolAiQuery query) {
        Evidence evidence = pickEvidence(candidate, query);
        if (evidence == null) return null;

        List<String> codes = new ArrayList<>();
        Set<String> missing = new LinkedHashSet<>();
        List<String> evidenceFacts = new ArrayList<>();
        List<String> gapFacts = new ArrayList<>();
        int applicable = 0;
        int known = 0;
        double satisfied = 0;

        String category = first(query.required().categorySlug(), query.preferred().categorySlug());
        if (category != null) {
            applicable += WEIGHT_CATEGORY;
            if (candidate.categories().contains(category)) {
                known += WEIGHT_CATEGORY;
                satisfied += WEIGHT_CATEGORY;
                codes.add(CATEGORY_MATCH);
                evidenceFacts.add("danh mục " + category);
            } else if (candidate.categories().isEmpty()) {
                missing.add(MISSING_CATEGORIES);
            } else {
                known += WEIGHT_CATEGORY;
                codes.add(CATEGORY_MISMATCH);
                gapFacts.add("chưa có danh mục " + category);
            }
        }

        Budget budget = budget(query);
        if (budget.active()) {
            applicable += WEIGHT_BUDGET;
            List<PackageRow> inRange = candidate.packages().stream().filter(budget::matches).toList();
            if (!inRange.isEmpty()) {
                known += WEIGHT_BUDGET;
                satisfied += WEIGHT_BUDGET;
                codes.add(BUDGET_IN_RANGE);
                PackageRow fact = inRange.get(0);
                evidenceFacts.add("gói " + fact.type() + " " + money(fact.price()) + " VND trên "
                        + fact.platform() + " trong ngân sách");
            } else if (candidate.packages().isEmpty()) {
                missing.add(MISSING_PRICING);
            } else {
                known += WEIGHT_BUDGET;
                codes.add(BUDGET_OUT_OF_RANGE);
                gapFacts.add(budgetGap(budget));
            }
        }

        Set<Platform> platforms = platforms(query);
        if (!platforms.isEmpty()) {
            applicable += WEIGHT_PLATFORM;
            if (candidate.channels().isEmpty()) {
                missing.add(MISSING_CHANNELS);
            } else if (budget.active() && candidate.packages().isEmpty()) {
                missing.add(MISSING_PRICING);
            } else {
                int qualifying = 0;
                List<Platform> missingPlatforms = new ArrayList<>();
                for (Platform platform : platforms) {
                    boolean hasChannel = candidate.channels().stream()
                            .anyMatch(channel -> platform.name().equalsIgnoreCase(channel.platform()));
                    boolean hasOffer = !budget.active() || candidate.packages().stream()
                            .anyMatch(pricing -> platform.name().equalsIgnoreCase(pricing.platform())
                                    && budget.matches(pricing));
                    if (hasChannel && hasOffer) qualifying++;
                    else missingPlatforms.add(platform);
                }
                double ratio = (double) qualifying / platforms.size();
                known += WEIGHT_PLATFORM;
                satisfied += WEIGHT_PLATFORM * ratio;
                codes.add(ratio >= 1.0 ? PLATFORM_MATCH : ratio <= 0.0 ? PLATFORM_MISMATCH : PLATFORM_PARTIAL);
                if (ratio >= 1.0) {
                    evidenceFacts.add("nền tảng " + names(platforms));
                } else {
                    if (ratio > 0.0) evidenceFacts.add("nền tảng khớp " + qualifying + "/" + platforms.size());
                    gapFacts.add(platformGap(candidate, missingPlatforms));
                }
            }
        }

        FollowerBounds followers = followers(query);
        if (followers != null) {
            applicable += WEIGHT_FOLLOWERS;
            if (candidate.channels().isEmpty()) {
                missing.add(MISSING_CHANNELS);
            } else {
                ChannelRow inBounds = candidate.channels().stream()
                        .filter(channel -> followers.contains(channel.followers())).findFirst().orElse(null);
                if (inBounds != null) {
                    known += WEIGHT_FOLLOWERS;
                    satisfied += WEIGHT_FOLLOWERS;
                    codes.add(FOLLOWERS_IN_RANGE);
                    evidenceFacts.add("kênh " + inBounds.platform() + " " + inBounds.followers()
                            + " follower trong khoảng yêu cầu");
                } else {
                    known += WEIGHT_FOLLOWERS;
                    codes.add(FOLLOWERS_OUT_OF_RANGE);
                    gapFacts.add("kênh ngoài khoảng follower yêu cầu");
                }
            }
        }

        if (engagementEnabled) {
            applicable += WEIGHT_ENGAGEMENT;
            ChannelRow channel = evidence.channel();
            Double ratio = channel == null ? null : engagementRatio(channel.engagementRate());
            if (channel == null) {
                missing.add(MISSING_CHANNELS);
            } else if (ratio == null) {
                missing.add(MISSING_ENGAGEMENT);
            } else {
                double component = Math.min(1.0, ratio / ENGAGEMENT_TARGET);
                known += WEIGHT_ENGAGEMENT;
                satisfied += WEIGHT_ENGAGEMENT * component;
                codes.add(ENGAGEMENT_SCORED);
                evidenceFacts.add("engagement " + percent(ratio));
            }
        }

        if (ratingEnabled) {
            applicable += WEIGHT_RATING;
            if (candidate.row().reviewCount() <= 0 || candidate.row().avgRating() == null) {
                missing.add(MISSING_RATING);
            } else {
                double component = clamp(candidate.row().avgRating().doubleValue() / 5.0);
                known += WEIGHT_RATING;
                satisfied += WEIGHT_RATING * component;
                codes.add(RATING_SCORED);
                evidenceFacts.add("đánh giá "
                        + candidate.row().avgRating().stripTrailingZeros().toPlainString() + "/5");
            }
        }

        if (completedHistoryEnabled) {
            applicable += WEIGHT_COMPLETED;
            double component = Math.min(1.0, (double) candidate.completedBookings() / COMPLETED_TARGET);
            known += WEIGHT_COMPLETED;
            satisfied += WEIGHT_COMPLETED * component;
            codes.add(COMPLETED_HISTORY_SCORED);
            if (candidate.completedBookings() > 0) {
                evidenceFacts.add(candidate.completedBookings() + " booking đã hoàn thành");
            }
        }

        if (goalFitEnabled && query.goal() != null) {
            Set<Platform> goalPlatforms = GOAL_PLATFORMS.getOrDefault(query.goal(), Set.of());
            if (!goalPlatforms.isEmpty()) {
                applicable += WEIGHT_GOAL;
                if (candidate.channels().isEmpty()) {
                    missing.add(MISSING_CHANNELS);
                } else {
                    boolean fits = candidate.channels().stream().anyMatch(channel -> goalPlatforms.stream()
                            .anyMatch(platform -> platform.name().equalsIgnoreCase(channel.platform())));
                    known += WEIGHT_GOAL;
                    satisfied += fits ? WEIGHT_GOAL : 0;
                    codes.add(GOAL_FIT_SCORED);
                    (fits ? evidenceFacts : gapFacts).add("mục tiêu " + query.goal());
                }
            }
        }

        Integer score = applicable == 0 || known == 0 ? null
                : (int) Math.round(100.0 * satisfied / applicable);
        Double coverage = applicable == 0 ? null : (double) known / applicable;
        if (score == null) codes.add(SCORE_UNAVAILABLE);
        return new Evaluation(candidate, evidence.channel(), evidence.pricing(), score, coverage,
                List.copyOf(codes), List.copyOf(missing), evidenceFacts, gapFacts);
    }

    /**
     * Preferred (soft) evidence first, then the lowest qualifying price, then stable ids. A tuple is
     * never assembled from rows outside the hard constraints.
     */
    private Evidence pickEvidence(Candidate candidate, KolAiQuery query) {
        List<ChannelRow> eligibleChannels = candidate.channels().stream()
                .filter(channel -> matchesChannel(channel, query.required())).toList();
        List<PackageRow> eligiblePackages = candidate.packages().stream()
                .filter(pricing -> matchesPackage(pricing, query.required())).toList();
        if (query.required().hasChannelConstraint() && eligibleChannels.isEmpty()) return null;
        if (query.required().hasPackageConstraint() && eligiblePackages.isEmpty()) return null;

        boolean softChannel = query.preferred().hasChannelConstraint();
        boolean softPackage = query.preferred().hasPackageConstraint();
        List<ChannelRow> softChannels = softChannel
                ? eligibleChannels.stream().filter(channel -> matchesChannel(channel, query.preferred())).toList()
                : eligibleChannels;
        List<PackageRow> softPackages = softPackage
                ? eligiblePackages.stream().filter(pricing -> matchesPackage(pricing, query.preferred())).toList()
                : eligiblePackages;

        List<ChannelRow> channelChoices = eligibleChannels.isEmpty()
                ? Collections.singletonList(null) : eligibleChannels;
        List<PackageRow> packageChoices = eligiblePackages.isEmpty()
                ? Collections.singletonList(null) : eligiblePackages;

        Pair best = null;
        for (ChannelRow channel : channelChoices) {
            for (PackageRow pricing : packageChoices) {
                boolean softOk = (!softChannel || (channel != null && softChannels.contains(channel)))
                        && (!softPackage || (pricing != null && softPackages.contains(pricing)));
                Pair pair = new Pair(channel, pricing, softOk);
                if (best == null || compare(pair, best) < 0) best = pair;
            }
        }
        return new Evidence(best.channel(), best.pricing());
    }

    private static boolean matchesChannel(ChannelRow channel, KolAiCriteria criteria) {
        if (!criteria.platforms().isEmpty() && criteria.platforms().stream()
                .noneMatch(platform -> platform.name().equalsIgnoreCase(channel.platform()))) {
            return false;
        }
        if (criteria.minFollowers() != null && channel.followers() < criteria.minFollowers()) return false;
        return criteria.maxFollowers() == null || channel.followers() <= criteria.maxFollowers();
    }

    private static boolean matchesPackage(PackageRow pricing, KolAiCriteria criteria) {
        if (pricing.price() == null) return false;
        if (criteria.minPrice() != null && pricing.price().compareTo(criteria.minPrice()) < 0) return false;
        if (criteria.maxPrice() != null && pricing.price().compareTo(criteria.maxPrice()) > 0) return false;
        return criteria.serviceType() == null || criteria.serviceType().name().equalsIgnoreCase(pricing.type());
    }

    private static int compare(Pair a, Pair b) {
        if (a.soft() != b.soft()) return a.soft() ? -1 : 1;
        int byPrice = Comparator.nullsLast(Comparator.<BigDecimal>naturalOrder())
                .compare(a.pricing() == null ? null : a.pricing().price(),
                        b.pricing() == null ? null : b.pricing().price());
        if (byPrice != 0) return byPrice;
        int byPlatform = platformOf(a.channel()).compareTo(platformOf(b.channel()));
        if (byPlatform != 0) return byPlatform;
        int byChannel = Long.compare(idOf(a.channel()), idOf(b.channel()));
        if (byChannel != 0) return byChannel;
        return Long.compare(idOf(a.pricing()), idOf(b.pricing()));
    }

    private static String platformOf(ChannelRow channel) {
        return channel == null ? "" : channel.platform();
    }

    private static Long idOf(ChannelRow channel) {
        return channel == null ? Long.MAX_VALUE : channel.id();
    }

    private static Long idOf(PackageRow pricing) {
        return pricing == null ? Long.MAX_VALUE : pricing.id();
    }

    private static String first(String required, String preferred) {
        return required != null ? required : preferred;
    }

    private static Set<Platform> platforms(KolAiQuery query) {
        if (!query.required().platforms().isEmpty()) return query.required().platforms();
        return query.preferred().platforms();
    }

    private static FollowerBounds followers(KolAiQuery query) {
        KolAiCriteria required = query.required();
        KolAiCriteria preferred = query.preferred();
        if (required.minFollowers() != null || required.maxFollowers() != null) {
            return new FollowerBounds(required.minFollowers(), required.maxFollowers());
        }
        if (preferred.minFollowers() != null || preferred.maxFollowers() != null) {
            return new FollowerBounds(preferred.minFollowers(), preferred.maxFollowers());
        }
        return null;
    }

    private static Budget budget(KolAiQuery query) {
        KolAiCriteria required = query.required();
        KolAiCriteria preferred = query.preferred();
        boolean requiredHasPrice = required.minPrice() != null || required.maxPrice() != null;
        BigDecimal min = requiredHasPrice ? required.minPrice() : preferred.minPrice();
        BigDecimal max = requiredHasPrice ? required.maxPrice() : preferred.maxPrice();
        PricingPackageType type = required.serviceType() != null ? required.serviceType() : preferred.serviceType();
        return new Budget(min, max, type);
    }

    private static String platformGap(Candidate candidate, List<Platform> missing) {
        List<String> noChannel = new ArrayList<>();
        List<String> noOffer = new ArrayList<>();
        for (Platform platform : missing) {
            boolean hasChannel = candidate.channels().stream()
                    .anyMatch(channel -> platform.name().equalsIgnoreCase(channel.platform()));
            (hasChannel ? noOffer : noChannel).add(platform.name());
        }
        List<String> parts = new ArrayList<>();
        if (!noChannel.isEmpty()) parts.add("chưa có kênh " + String.join("/", noChannel));
        if (!noOffer.isEmpty()) parts.add("chưa có gói " + String.join("/", noOffer) + " phù hợp ngân sách/định dạng");
        return String.join("; ", parts);
    }

    private static String budgetGap(Budget budget) {
        StringBuilder gap = new StringBuilder("chưa có gói");
        if (budget.type() != null) gap.append(" ").append(budget.type().name());
        gap.append(" trong ngân sách yêu cầu");
        return gap.toString();
    }

    private static String names(Set<Platform> platforms) {
        return platforms.stream().map(Enum::name).sorted().collect(Collectors.joining("/"));
    }

    private static String money(BigDecimal value) {
        return value.setScale(0, RoundingMode.HALF_UP).toPlainString();
    }

    private static String percent(double ratio) {
        return String.format(Locale.ROOT, "%.1f%%", ratio * 100.0);
    }

    private static double clamp(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static Double engagementRatio(BigDecimal value) {
        if (value == null) return null;
        BigDecimal ratio = value.compareTo(BigDecimal.ONE) > 0
                ? value.divide(BigDecimal.valueOf(100), 4, RoundingMode.HALF_UP)
                : value;
        return ratio.doubleValue();
    }

    private static String render(Evaluation evaluation, long ties) {
        StringBuilder out = new StringBuilder();
        if (evaluation.score() == null) {
            out.append("Chưa đủ tiêu chí để chấm điểm phù hợp.");
        } else {
            out.append("Phù hợp ").append(evaluation.score()).append("/100 (thang ").append(SCORE_VERSION)
                    .append(", độ phủ ").append(Math.round(evaluation.coverage() * 100)).append("%).");
        }
        if (!evaluation.evidenceFacts().isEmpty()) {
            out.append(" Khớp: ").append(String.join("; ", evaluation.evidenceFacts())).append(".");
        }
        if (!evaluation.gapFacts().isEmpty()) {
            out.append(" Chưa khớp: ").append(String.join("; ", evaluation.gapFacts())).append(".");
        }
        if (!evaluation.missing().isEmpty()) {
            out.append(" Thiếu dữ liệu: ")
                    .append(evaluation.missing().stream().map(KolRecommendationRanker::missingLabel)
                            .collect(Collectors.joining(", ")))
                    .append(".");
        }
        if (ties > 1) {
            out.append(" Cùng mức phù hợp với ").append(ties - 1).append(" hồ sơ khác.");
        }
        return out.toString();
    }

    private static String missingLabel(String signal) {
        return switch (signal) {
            case MISSING_CATEGORIES -> "danh mục";
            case MISSING_PRICING -> "bảng giá";
            case MISSING_CHANNELS -> "kênh";
            case MISSING_ENGAGEMENT -> "engagement";
            case MISSING_RATING -> "đánh giá";
            default -> signal;
        };
    }

}
