package kolbooking.datn.review;

import jakarta.persistence.EntityManager;
import kolbooking.datn.review.domain.Review;
import kolbooking.datn.review.domain.ReviewDirection;
import kolbooking.datn.review.repository.ReviewRepository;
import kolbooking.datn.review.service.ReviewAuthorEnricher;
import kolbooking.datn.review.service.ReviewService;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@Transactional
@EnabledIfEnvironmentVariable(named = "REVIEW_DISPOSABLE_DB", matches = "true")
class ReviewQueryPostgresTest {
    @Autowired EntityManager em;
    @Autowired ReviewService service;
    @Autowired ReviewAuthorEnricher legacyMapper;
    @Autowired ReviewRepository reviews;

    @Test
    void bothDirectionsMatchOldMappingWithConstantQueryBudget() {
        var stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        for (var direction : ReviewDirection.values()) {
            long target = em.createQuery("select r.targetId from Review r where r.direction = :direction " +
                    "group by r.targetId order by count(r) desc", Long.class)
                    .setParameter("direction", direction).setMaxResults(1).getSingleResult();
            // Avoid assuming an order between rows whose timestamps are tied.
            em.createNativeQuery("update review set created_at = timestamp '2024-01-01' + id * interval '1 second' where target_id = :target")
                    .setParameter("target", target).executeUpdate();
            var all = em.createQuery("from Review r where r.targetId = :target order by r.createdAt desc", Review.class)
                    .setParameter("target", target).getResultList();
            var page = PageRequest.of(0, Math.min(5, all.size()));
            stats.clear();
            var expected = em.createQuery("from Review r where r.targetId = :target order by r.createdAt desc", Review.class)
                    .setParameter("target", target).setMaxResults(page.getPageSize()).getResultList().stream().map(legacyMapper::toDto).toList();
            long total = em.createQuery("select count(r) from Review r where r.targetId = :target", Long.class)
                    .setParameter("target", target).getSingleResult();
            assertThat(stats.getPrepareStatementCount()).isEqualTo(2 + expected.size());
            stats.clear();
            var result = service.listForUser(target, page);
            assertThat(result.getContent()).isEqualTo(expected);
            assertThat(result.getTotalElements()).isEqualTo(total);
            assertThat(stats.getPrepareStatementCount()).isEqualTo(2);
            var rating = reviews.ratingTotals(target);
            assertThat(rating.getReviewCount()).isEqualTo(total);
            assertThat(rating.average()).isEqualTo(BigDecimal.valueOf(all.stream().mapToLong(Review::getRating).sum())
                    .divide(BigDecimal.valueOf(total), 2, RoundingMode.HALF_UP));
        }
        Long tiedTarget = em.createQuery("select r.targetId from Review r group by r.targetId order by count(r) desc", Long.class)
                .setMaxResults(1).getSingleResult();
        em.createNativeQuery("update review set created_at = timestamp '2024-01-01' where target_id = :target")
                .setParameter("target", tiedTarget).executeUpdate();
        var full = service.listForUser(tiedTarget, PageRequest.of(0, 100)).getContent();
        assertThat(full).hasSizeGreaterThan(2);
        assertThat(service.listForUser(tiedTarget, PageRequest.of(0, 2)).getContent()).isEqualTo(full.subList(0, 2));
        assertThat(service.listForUser(tiedTarget, PageRequest.of(1, 2)).getContent()).isEqualTo(full.subList(2, 4));
        assertThat(reviews.ratingTotals(-1).average()).isEqualTo(BigDecimal.ZERO);
        assertThat(service.listForUser(-1L, PageRequest.of(2, 5))).isEmpty();
    }
}
