package kolbooking.datn.ai.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class AiConversationRepository {
    private final JdbcClient db;

    public record Row(UUID id, String state, long revision, Instant createdAt, Instant expiresAt,
                      Instant leaseUntil, Instant terminatedAt, String terminationReason) {}

    public Optional<Long> lockApprovedBrand(long userId) {
        return db.sql("SELECT id FROM brand_profile WHERE user_id = ? AND status = 'APPROVED' FOR UPDATE")
                .params(userId).query(Long.class).optional();
    }

    public Optional<Row> lockOwned(UUID id, long brandId, long userId) {
        return db.sql("""
                SELECT id, state::text, revision, created_at, expires_at, lease_until, terminated_at, termination_reason
                FROM ai_conversation WHERE id = ? AND brand_id = ? AND user_id = ? FOR UPDATE
                """).params(id, brandId, userId).query((rs, n) -> new Row(rs.getObject(1, UUID.class),
                rs.getString(2), rs.getLong(3), rs.getTimestamp(4).toInstant(), rs.getTimestamp(5).toInstant(),
                instant(rs.getTimestamp(6)), instant(rs.getTimestamp(7)), rs.getString(8))).optional();
    }

    public long countActive(long brandId, Instant now) {
        return db.sql("""
                SELECT count(*) FROM ai_conversation
                WHERE brand_id = ? AND terminated_at IS NULL AND expires_at > ?
                """).params(brandId, Timestamp.from(now)).query(Long.class).single();
    }

    public boolean evictLeastRecent(long brandId, Instant now) {
        Timestamp at = Timestamp.from(now);
        return db.sql("""
                UPDATE ai_conversation SET state = NULL, lease_id = NULL, lease_until = NULL,
                    terminated_at = ?, termination_reason = 'EVICTED'
                WHERE id = (SELECT id FROM ai_conversation WHERE brand_id = ? AND terminated_at IS NULL
                    AND expires_at > ? AND (lease_until IS NULL OR lease_until <= ?)
                    ORDER BY last_activity_at, id LIMIT 1 FOR UPDATE)
                """).params(at, brandId, at, at).update() == 1;
    }

    public void insert(UUID id, long brandId, long userId, String state, Instant now, Instant expiresAt) {
        db.sql("""
                INSERT INTO ai_conversation(id, brand_id, user_id, state, created_at, last_activity_at, expires_at)
                VALUES (?, ?, ?, CAST(? AS jsonb), ?, ?, ?)
                """).params(id, brandId, userId, state, Timestamp.from(now), Timestamp.from(now),
                Timestamp.from(expiresAt)).update();
    }

    public void reserve(UUID id, UUID leaseId, Instant until) {
        db.sql("UPDATE ai_conversation SET lease_id = ?, lease_until = ? WHERE id = ?")
                .params(leaseId, Timestamp.from(until), id).update();
    }

    public boolean commit(UUID id, UUID leaseId, long revision, String state, Instant now, Instant expiresAt) {
        Timestamp at = Timestamp.from(now);
        return db.sql("""
                UPDATE ai_conversation SET state = CAST(? AS jsonb), revision = revision + 1,
                    last_activity_at = ?, expires_at = ?, lease_id = NULL, lease_until = NULL
                WHERE id = ? AND lease_id = ? AND revision = ? AND terminated_at IS NULL
                    AND expires_at > ? AND lease_until > ?
                """).params(state, at, Timestamp.from(expiresAt), id, leaseId, revision, at, at).update() == 1;
    }

    public void release(UUID id, UUID leaseId) {
        db.sql("UPDATE ai_conversation SET lease_id = NULL, lease_until = NULL WHERE id = ? AND lease_id = ?")
                .params(id, leaseId).update();
    }

    public void purge(Instant now, Instant tombstoneCutoff) {
        db.sql("""
                UPDATE ai_conversation SET state = NULL, lease_id = NULL, lease_until = NULL,
                    terminated_at = expires_at, termination_reason = 'EXPIRED'
                WHERE id IN (SELECT id FROM ai_conversation WHERE terminated_at IS NULL AND expires_at <= ?
                    ORDER BY expires_at LIMIT 500 FOR UPDATE SKIP LOCKED)
                """).param(Timestamp.from(now)).update();
        db.sql("""
                DELETE FROM ai_conversation WHERE id IN (SELECT id FROM ai_conversation WHERE terminated_at <= ?
                    ORDER BY terminated_at LIMIT 500 FOR UPDATE SKIP LOCKED)
                """).param(Timestamp.from(tombstoneCutoff)).update();
    }

    private static Instant instant(Timestamp value) { return value == null ? null : value.toInstant(); }
}
