package kolbooking.datn.kol.service;

import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Join;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import kolbooking.datn.auth.domain.AppUser;
import kolbooking.datn.auth.domain.UserStatus;
import kolbooking.datn.common.domain.Category;
import kolbooking.datn.kol.domain.KolProfile;
import kolbooking.datn.kol.domain.KolProfileStatus;
import kolbooking.datn.kol.dto.KolAiCriteria;
import org.springframework.data.jpa.domain.Specification;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * AI-scoped eligibility: a KOL must be APPROVED and the owning account must be ACTIVE.
 * The public search keeps its own APPROVED-only rule; this difference is deliberate and
 * lives only under the AI dispatcher.
 */
public final class KolAiSpecification {

    private KolAiSpecification() {}

    public static Specification<KolProfile> matches(KolAiCriteria c) {
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("status"), KolProfileStatus.APPROVED));
            predicates.add(activeOwner(root, query, cb));

            if (c.categorySlug() != null && query != null) {
                Subquery<Long> sub = query.subquery(Long.class);
                Root<KolProfile> corr = sub.correlate(root);
                Join<KolProfile, Category> catJoin = corr.join("categories");
                sub.select(cb.literal(1L)).where(cb.equal(catJoin.get("slug"), c.categorySlug()));
                predicates.add(cb.exists(sub));
            }
            if (c.city() != null) {
                predicates.add(cb.equal(cb.lower(root.get("city")), c.city().toLowerCase(Locale.ROOT)));
            }
            if (c.country() != null) {
                predicates.add(cb.equal(cb.lower(root.get("country")), c.country().toLowerCase(Locale.ROOT)));
            }
            if (c.gender() != null) {
                predicates.add(cb.equal(root.get("gender"), c.gender()));
            }
            if (c.hasChannelConstraint() && query != null) {
                predicates.add(KolSpecification.channelMatch(root, query, cb, c.platforms(),
                        c.minFollowers(), c.maxFollowers()));
            }
            if (c.hasPackageConstraint() && query != null) {
                predicates.add(KolSpecification.packageMatch(root, query, cb, c.minPrice(), c.maxPrice(),
                        c.serviceType()));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
    }

    private static Predicate activeOwner(Root<KolProfile> root, CriteriaQuery<?> query, CriteriaBuilder cb) {
        Subquery<Long> sub = query.subquery(Long.class);
        Root<AppUser> user = sub.from(AppUser.class);
        sub.select(cb.literal(1L)).where(
                cb.equal(user.get("id"), root.get("userId")),
                cb.equal(user.get("status"), UserStatus.ACTIVE));
        return cb.exists(sub);
    }
}
