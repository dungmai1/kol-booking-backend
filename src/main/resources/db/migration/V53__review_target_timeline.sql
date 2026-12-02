-- Serve a target's newest reviews directly in page order. The leading column
-- also supports target-only aggregate/count queries and foreign key checks.
CREATE INDEX idx_review_target_created ON review (target_id, created_at DESC, id DESC);
DROP INDEX idx_review_target;
