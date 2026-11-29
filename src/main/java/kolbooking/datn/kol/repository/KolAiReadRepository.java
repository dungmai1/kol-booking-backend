package kolbooking.datn.kol.repository;

import kolbooking.datn.kol.dto.KolAiCriteria;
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
 * Read projection for the AI dispatcher. It returns the concrete channel and package rows that
 * satisfied the criteria instead of the denormalized profile aggregates, and re-checks
 * eligibility (APPROVED profile, ACTIVE owner) at dereference time.
 */
@Repository
@RequiredArgsConstructor
public class KolAiReadRepository {
    private final JdbcClient db;

    public record ChannelRow(Long id, String platform, String url, String username, long followers,
                             BigDecimal engagementRate, boolean verified) {}

    public record PackageRow(Long id, String type, String platform, BigDecimal price) {}

    public record Row(Long kolId, String slug, String displayName, String avatarUrl, BigDecimal avgRating,
                      int reviewCount, BigDecimal minPrice, ChannelRow matchedChannel, PackageRow matchedPackage) {}

    public Map<Long, Row> load(Collection<Long> kolIds, KolAiCriteria criteria) {
        if (kolIds.isEmpty()) return Map.of();
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT k.id, k.slug, k.display_name, k.avatar_url, k.avg_rating, k.review_count, k.min_price,
                       ch.id AS channel_id, ch.platform AS channel_platform, ch.url AS channel_url,
                       ch.username AS channel_username, ch.follower_count AS channel_followers,
                       ch.engagement_rate AS channel_engagement, ch.verified AS channel_verified,
                       pk.id AS package_id, pk.type AS package_type, pk.platform AS package_platform,
                       pk.price AS package_price
                FROM kol_profile k
                JOIN app_user u ON u.id = k.user_id AND u.status = 'ACTIVE'
                LEFT JOIN LATERAL (
                    SELECT c.id, c.platform, c.url, c.username, c.follower_count, c.engagement_rate, c.verified
                    FROM kol_social_channel c
                    WHERE c.kol_profile_id = k.id
                """);
        if (!criteria.platforms().isEmpty()) {
            sql.append(" AND c.platform IN (").append(placeholders(criteria.platforms().size())).append(")");
            criteria.platforms().forEach(platform -> params.add(platform.name()));
        }
        if (criteria.minFollowers() != null) {
            sql.append(" AND c.follower_count >= ?");
            params.add(criteria.minFollowers());
        }
        if (criteria.maxFollowers() != null) {
            sql.append(" AND c.follower_count <= ?");
            params.add(criteria.maxFollowers());
        }
        sql.append(" ORDER BY c.follower_count DESC, c.id LIMIT 1) ch ON TRUE");
        sql.append("""
                 LEFT JOIN LATERAL (
                    SELECT p.id, p.type, p.platform, p.price
                    FROM kol_pricing_package p
                    WHERE p.kol_profile_id = k.id
                """);
        if (criteria.minPrice() != null) {
            sql.append(" AND p.price >= ?");
            params.add(criteria.minPrice());
        }
        if (criteria.maxPrice() != null) {
            sql.append(" AND p.price <= ?");
            params.add(criteria.maxPrice());
        }
        if (criteria.serviceType() != null) {
            sql.append(" AND p.type = ?");
            params.add(criteria.serviceType().name());
        }
        sql.append(" ORDER BY p.price, p.id LIMIT 1) pk ON TRUE");
        sql.append(" WHERE k.status = 'APPROVED' AND k.id IN (").append(placeholders(kolIds.size())).append(")");
        params.addAll(kolIds);

        Map<Long, Row> rows = new LinkedHashMap<>();
        db.sql(sql.toString()).params(params).query((rs, index) -> {
            Long channelId = rs.getObject("channel_id", Long.class);
            ChannelRow channel = channelId == null ? null : new ChannelRow(channelId,
                    rs.getString("channel_platform"), rs.getString("channel_url"), rs.getString("channel_username"),
                    rs.getLong("channel_followers"), rs.getBigDecimal("channel_engagement"),
                    rs.getBoolean("channel_verified"));
            Long packageId = rs.getObject("package_id", Long.class);
            PackageRow pricing = packageId == null ? null : new PackageRow(packageId,
                    rs.getString("package_type"), rs.getString("package_platform"),
                    rs.getBigDecimal("package_price"));
            return new Row(rs.getLong("id"), rs.getString("slug"), rs.getString("display_name"),
                    rs.getString("avatar_url"), rs.getBigDecimal("avg_rating"), rs.getInt("review_count"),
                    rs.getBigDecimal("min_price"), channel, pricing);
        }).list().forEach(row -> rows.put(row.kolId(), row));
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

    private record CategoryByKol(Long kolId, String slug) {}

    private static String placeholders(int count) {
        return String.join(", ", java.util.Collections.nCopies(count, "?"));
    }
}
