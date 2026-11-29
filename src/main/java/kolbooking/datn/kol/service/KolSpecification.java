package kolbooking.datn.kol.service;

import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Join;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import kolbooking.datn.common.domain.Category;
import kolbooking.datn.kol.domain.KolPricingPackage;
import kolbooking.datn.kol.domain.KolProfile;
import kolbooking.datn.kol.domain.KolProfileStatus;
import kolbooking.datn.kol.domain.KolSocialChannel;
import kolbooking.datn.kol.domain.Platform;
import kolbooking.datn.kol.domain.PricingPackageType;
import kolbooking.datn.kol.dto.KolSearchFilter;
import org.springframework.data.jpa.domain.Specification;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public final class KolSpecification {

    private KolSpecification() {}

    public static Specification<KolProfile> matches(KolSearchFilter f) {
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("status"), KolProfileStatus.APPROVED));

            if (f.hasText()) {
                String like = "%" + f.q().toLowerCase().trim() + "%";
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("displayName")), like),
                        cb.like(root.get("slug"), like)
                ));
            }
            if (f.city() != null && !f.city().isBlank()) {
                predicates.add(cb.equal(cb.lower(root.get("city")), f.city().toLowerCase()));
            }
            if (f.country() != null && !f.country().isBlank()) {
                predicates.add(cb.equal(cb.lower(root.get("country")), f.country().toLowerCase()));
            }
            if (f.gender() != null) {
                predicates.add(cb.equal(root.get("gender"), f.gender()));
            }
            if (f.minRating() != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("avgRating"), f.minRating()));
            }
            if (f.hasCategories() && query != null) {
                Subquery<Long> sub = query.subquery(Long.class);
                Root<KolProfile> corr = sub.correlate(root);
                Join<KolProfile, Category> catJoin = corr.join("categories");
                sub.select(cb.literal(1L))
                        .where(catJoin.get("id").in(f.categoryIds()));
                predicates.add(cb.exists(sub));
            }
            if (query != null && (f.hasPlatforms() || f.minFollower() != null || f.maxFollower() != null)) {
                predicates.add(channelMatch(root, query, cb, f.platforms(), f.minFollower(), f.maxFollower()));
            }
            if (query != null && (f.minPrice() != null || f.maxPrice() != null)) {
                predicates.add(packageMatch(root, query, cb, f.minPrice(), f.maxPrice(), null));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
    }

    /**
     * One channel row must satisfy every channel constraint together (platform and follower range),
     * so "TikTok above 100k" cannot be met by a TikTok row plus an unrelated YouTube row.
     */
    public static Predicate channelMatch(Root<KolProfile> root, CriteriaQuery<?> query, CriteriaBuilder cb,
            Set<Platform> platforms, Long minFollower, Long maxFollower) {
        Subquery<Long> sub = query.subquery(Long.class);
        Root<KolProfile> corr = sub.correlate(root);
        Join<KolProfile, KolSocialChannel> chJoin = corr.join("channels");
        List<Predicate> chPreds = new ArrayList<>();
        if (platforms != null && !platforms.isEmpty()) {
            chPreds.add(chJoin.get("platform").in(platforms));
        }
        if (minFollower != null) {
            chPreds.add(cb.greaterThanOrEqualTo(chJoin.get("followerCount"), minFollower));
        }
        if (maxFollower != null) {
            chPreds.add(cb.lessThanOrEqualTo(chJoin.get("followerCount"), maxFollower));
        }
        sub.select(cb.literal(1L));
        if (!chPreds.isEmpty()) {
            sub.where(chPreds.toArray(new Predicate[0]));
        }
        return cb.exists(sub);
    }

    /**
     * One package row must satisfy the budget range and service type together, so a cheap POST
     * package cannot stand in for an expensive VIDEO package (or the other way round).
     */
    public static Predicate packageMatch(Root<KolProfile> root, CriteriaQuery<?> query, CriteriaBuilder cb,
            BigDecimal minPrice, BigDecimal maxPrice, PricingPackageType serviceType) {
        Subquery<Long> sub = query.subquery(Long.class);
        Root<KolProfile> corr = sub.correlate(root);
        Join<KolProfile, KolPricingPackage> pkJoin = corr.join("pricingPackages");
        List<Predicate> pkPreds = new ArrayList<>();
        if (minPrice != null) {
            pkPreds.add(cb.greaterThanOrEqualTo(pkJoin.get("price"), minPrice));
        }
        if (maxPrice != null) {
            pkPreds.add(cb.lessThanOrEqualTo(pkJoin.get("price"), maxPrice));
        }
        if (serviceType != null) {
            pkPreds.add(cb.equal(pkJoin.get("type"), serviceType));
        }
        sub.select(cb.literal(1L));
        if (!pkPreds.isEmpty()) {
            sub.where(pkPreds.toArray(new Predicate[0]));
        }
        return cb.exists(sub);
    }
}
