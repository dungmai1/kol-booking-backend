CREATE TABLE ai_conversation (
    id UUID PRIMARY KEY,
    brand_id BIGINT NOT NULL REFERENCES brand_profile(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    state JSONB,
    revision BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL,
    last_activity_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    lease_id UUID,
    lease_until TIMESTAMPTZ,
    terminated_at TIMESTAMPTZ,
    termination_reason TEXT,
    CHECK ((lease_id IS NULL) = (lease_until IS NULL)),
    CHECK (
        (terminated_at IS NULL AND termination_reason IS NULL AND state IS NOT NULL)
        OR (terminated_at IS NOT NULL AND termination_reason IS NOT NULL
            AND termination_reason IN ('EXPIRED', 'EVICTED') AND state IS NULL AND lease_id IS NULL)
    )
);
CREATE INDEX ai_conversation_owner_lru ON ai_conversation (brand_id, last_activity_at, id)
    WHERE terminated_at IS NULL;
CREATE INDEX ai_conversation_expiry ON ai_conversation (expires_at) WHERE terminated_at IS NULL;
CREATE INDEX ai_conversation_purge ON ai_conversation (terminated_at) WHERE terminated_at IS NOT NULL;
