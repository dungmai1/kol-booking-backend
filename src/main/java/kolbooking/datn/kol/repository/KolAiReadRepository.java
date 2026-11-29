package kolbooking.datn.kol.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read projection for the AI dispatcher. Profiles are dereferenced with the eligibility re-check
 * (APPROVED profile, ACTIVE owner), and every concrete channel/package row is returned so the
 * ranker can pick evidence from real rows instead of profile aggregates.
 */
@Repository
@RequiredArgsConstructor
public class KolAiReadRepository {
    private final JdbcClient db;

    public record ChannelRow(Long id, String platform, String url, String username, long followers,
                             BigDecimal engagementRate, boolean verified) {}

    public record PackageRow(Long id, String type, String platform, BigDecimal price) {}

    public record Row(Long kolId, String slug, String displayName, String avatarUrl, BigDecimal avgRating,
                      int reviewCount, BigDecimal minPrice) {}

    public Map<Long, Row> load(Collection<Long> kolIds) {
        if (kolIds.isEmpty()) return Map.of();
        Map<Long, Row> rows = new LinkedHashMap<>();
        db.sql("""
                SELECT k.id, k.slug, k.display_name, k.avatar_url, k.avg_rating, k.review_count, k.min_price
                FROM kol_profile k
                JOIN app_user u ON u.id = k.user_id AND u.status = 'ACTIVE'
                WHERE k.status = 'APPROVED' AND k.id IN (%s)
                """.formatted(placeholders(kolIds.size())))
                .params(List.copyOf(kolIds))
                .query((rs, index) -> new Row(rs.getLong("id"), rs.getString("slug"),
                        rs.getString("display_name"), rs.getString("avatar_url"), rs.getBigDecimal("avg_rating"),
                        rs.getInt("review_count"), rs.getBigDecimal("min_price")))
                .list().forEach(row -> rows.put(row.kolId(), row));
        return rows;
    }

    public Map<Long, List<ChannelRow>> channels(Collection<Long> kolIds) {
        if (kolIds.isEmpty()) return Map.of();
        Map<Long, List<ChannelRow>> byKol = new LinkedHashMap<>();
        db.sql("""
                SELECT kol_profile_id, id, platform, url, username, follower_count, engagement_rate, verified
                FROM kol_social_channel WHERE kol_profile_id IN (%s)
                ORDER BY kol_profile_id, platform, id
                """.formatted(placeholders(kolIds.size())))
                .params(List.copyOf(kolIds))
                .query((rs, index) -> new ChannelByKol(rs.getLong("kol_profile_id"), new ChannelRow(
                        rs.getLong("id"), rs.getString("platform"), rs.getString("url"),
                        rs.getString("username"), rs.getLong("follower_count"),
                        rs.getBigDecimal("engagement_rate"), rs.getBoolean("verified"))))
                .list()
                .forEach(row -> byKol.computeIfAbsent(row.kolId(), key -> new ArrayList<>()).add(row.channel()));
        return byKol;
    }

    public Map<Long, List<PackageRow>> packages(Collection<Long> kolIds) {
        if (kolIds.isEmpty()) return Map.of();
        Map<Long, List<PackageRow>> byKol = new LinkedHashMap<>();
        db.sql("""
                SELECT kol_profile_id, id, type, platform, price
                FROM kol_pricing_package WHERE kol_profile_id IN (%s)
                ORDER BY kol_profile_id, price, id
                """.formatted(placeholders(kolIds.size())))
                .params(List.copyOf(kolIds))
                .query((rs, index) -> new PackageByKol(rs.getLong("kol_profile_id"), new PackageRow(
                        rs.getLong("id"), rs.getString("type"), rs.getString("platform"),
                        rs.getBigDecimal("price"))))
                .list()
                .forEach(row -> byKol.computeIfAbsent(row.kolId(), key -> new ArrayList<>()).add(row.packageRow()));
        return byKol;
    }

    public Map<Long, List<String>> categorySlugs(Collection<Long> kolIds) {
        if (kolIds.isEmpty()) return Map.of();
        Map<Long, List<String>> byKol = new LinkedHashMap<>();
        db.sql("""
                SELECT kc.kol_profile_id, c.slug FROM kol_category kc
                JOIN category c ON c.id = kc.category_id
                WHERE kc.kol_profile_id IN (%s)
                ORDER BY kc.kol_profile_id, c.slug
                """.formatted(placeholders(kolIds.size())))
                .params(List.copyOf(kolIds))
                .query((rs, index) -> new CategoryByKol(rs.getLong("kol_profile_id"), rs.getString("slug")))
                .list()
                .forEach(row -> byKol.computeIfAbsent(row.kolId(), key -> new ArrayList<>()).add(row.slug()));
        return byKol;
    }

    private record ChannelByKol(Long kolId, ChannelRow channel) {}

    private record PackageByKol(Long kolId, PackageRow packageRow) {}

    private record CategoryByKol(Long kolId, String slug) {}

    private static String placeholders(int count) {
        return String.join(", ", java.util.Collections.nCopies(count, "?"));
    }
}
