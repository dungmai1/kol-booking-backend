package kolbooking.datn.kol.dto;

import kolbooking.datn.kol.domain.Gender;
import kolbooking.datn.kol.domain.Platform;
import kolbooking.datn.kol.domain.PricingPackageType;

import java.math.BigDecimal;
import java.util.Set;

/**
 * Canonical, already-validated KOL search criteria used by the AI dispatcher.
 * One flat set: every present field is a hard filter, nothing is silently widened.
 */
public record KolAiCriteria(
        String categorySlug,
        Set<Platform> platforms,
        Long minFollowers,
        Long maxFollowers,
        BigDecimal minPrice,
        BigDecimal maxPrice,
        String city,
        String country,
        Gender gender,
        PricingPackageType serviceType
) {
    public KolAiCriteria {
        platforms = platforms == null ? Set.of() : Set.copyOf(platforms);
    }

    public boolean hasChannelConstraint() {
        return !platforms.isEmpty() || minFollowers != null || maxFollowers != null;
    }

    public boolean hasPackageConstraint() {
        return minPrice != null || maxPrice != null || serviceType != null;
    }

    public boolean isEmpty() {
        return categorySlug == null && !hasChannelConstraint() && !hasPackageConstraint()
                && city == null && country == null && gender == null;
    }

    public static KolAiCriteria empty() {
        return new KolAiCriteria(null, Set.of(), null, null, null, null, null, null, null, null);
    }
}
