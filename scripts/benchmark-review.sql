-- Run with psql -X -v ON_ERROR_STOP=1 -f scripts/benchmark-review.sql on a migrated disposable DB.
-- Fixture objects are session-local; no production data is needed or modified.
BEGIN;
CREATE TEMP TABLE bench_review AS SELECT * FROM review WITH NO DATA;
INSERT INTO bench_review (id, booking_id, author_id, target_id, direction, rating, comment, created_at, updated_at)
SELECT i, i, i % 1000, i % 100, 'BRAND_TO_KOL', 1+i%5, repeat('x', 120),
       timestamp '2024-01-01' + i * interval '1 second', timestamp '2024-04-01'
FROM generate_series(1, 200000) i;
CREATE INDEX bench_target ON bench_review(target_id);
ANALYZE bench_review;
\echo Baseline page (without the per-author selects); baseline rating input
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM bench_review WHERE target_id=42 ORDER BY created_at DESC LIMIT 20;
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM bench_review WHERE target_id=42 ORDER BY created_at DESC;
CREATE INDEX bench_target_created ON bench_review(target_id, created_at DESC, id DESC);
DROP INDEX bench_target;
\echo Optimized page including author fields; aggregate rating
EXPLAIN (ANALYZE, BUFFERS) SELECT r.*, coalesce(b.company_name,k.display_name), coalesce(b.logo_url,k.avatar_url), k.slug,b.id
FROM bench_review r LEFT JOIN brand_profile b ON b.user_id=r.author_id AND r.direction='BRAND_TO_KOL'
LEFT JOIN kol_profile k ON k.user_id=r.author_id AND r.direction='KOL_TO_BRAND'
WHERE r.target_id=42 ORDER BY r.created_at DESC, r.id DESC LIMIT 20;
EXPLAIN (ANALYZE, BUFFERS) SELECT count(*),coalesce(sum(rating),0) FROM bench_review WHERE target_id=42;
ROLLBACK;
