package kolbooking.datn.review.repository;

import kolbooking.datn.review.domain.Review;
import kolbooking.datn.review.domain.ReviewDirection;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import org.springframework.data.jpa.repository.Query;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;

public interface ReviewRepository extends JpaRepository<Review, Long> {
    boolean existsByBookingIdAndDirection(Long bookingId, ReviewDirection direction);
    Optional<Review> findByBookingIdAndDirection(Long bookingId, ReviewDirection direction);
    interface RatingTotals {
        long getReviewCount();
        long getRatingSum();

        default BigDecimal average() {
            return getReviewCount() == 0 ? BigDecimal.ZERO : BigDecimal.valueOf(getRatingSum())
                    .divide(BigDecimal.valueOf(getReviewCount()), 2, RoundingMode.HALF_UP);
        }
    }

    @Query("select count(r) as reviewCount, coalesce(sum(r.rating), 0L) as ratingSum from Review r where r.targetId = :targetId")
    RatingTotals ratingTotals(long targetId);

    interface AuthoredReview {
        Review getReview();
        String getDisplayName();
        String getAvatarUrl();
        String getKolSlug();
        Long getBrandId();
    }

    @Query(value = """
            select r as review, coalesce(b.companyName, k.displayName) as displayName,
                   coalesce(b.logoUrl, k.avatarUrl) as avatarUrl, k.slug as kolSlug, b.id as brandId
            from Review r
            left join BrandProfile b on b.userId = r.authorId and r.direction = BRAND_TO_KOL
            left join KolProfile k on k.userId = r.authorId and r.direction = KOL_TO_BRAND
            where r.targetId = :targetId order by r.createdAt desc, r.id desc
            """, countQuery = "select count(r) from Review r where r.targetId = :targetId")
    Page<AuthoredReview> pageWithAuthors(long targetId, Pageable pageable);
}
