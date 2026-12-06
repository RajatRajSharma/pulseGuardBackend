-- V4__replay_and_alerts.sql
-- Replay of failed deliveries (with an audit trail) and per-tenant alert settings.

-- A replay creates a NEW delivery; the failed one stays as it was, so the history is never rewritten.
-- replay_of   : the failed delivery this one was made from (null for a normal delivery)
-- replayed_at : set on the FAILED delivery when it was replayed, so a bulk replay does not send it twice
ALTER TABLE delivery ADD COLUMN replay_of   uuid;
ALTER TABLE delivery ADD COLUMN replayed_at timestamptz;

-- The bulk replay looks for "failed for good and not yet replayed" deliveries of one endpoint.
CREATE INDEX ix_delivery_replayable ON delivery (tenant_id, endpoint_id, created_at)
    WHERE status = 'DLQ' AND replayed_at IS NULL;

-- REPLAY_AUDIT: who replayed what, and when. One row per replayed delivery.
-- No foreign keys, for the same reason as the delivery tables: the history must outlive the rows it points to.
CREATE TABLE replay_audit (
    id                   uuid        PRIMARY KEY,
    tenant_id            uuid        NOT NULL,
    original_delivery_id uuid        NOT NULL,
    new_delivery_id      uuid        NOT NULL,
    requested_by         text        NOT NULL,          -- the API key that asked
    idempotency_key      text,                          -- client-chosen, to make a repeated request harmless
    bulk_id              uuid,                          -- groups the rows of one bulk replay
    created_at           timestamptz NOT NULL DEFAULT now()
);
-- The same key can be used once per tenant. A second request with it returns the first result.
CREATE UNIQUE INDEX uq_replay_audit_idempotency ON replay_audit (tenant_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
CREATE INDEX ix_replay_audit_original ON replay_audit (tenant_id, original_delivery_id);

-- ALERT_SETTING: who is told when something fails. One row per tenant; no row means "no alerts".
CREATE TABLE alert_setting (
    tenant_id          uuid        PRIMARY KEY REFERENCES tenant (id),
    enabled            boolean     NOT NULL DEFAULT false,
    email              text,
    on_dead_letter     boolean     NOT NULL DEFAULT true,
    on_endpoint_paused boolean     NOT NULL DEFAULT true,
    updated_at         timestamptz NOT NULL DEFAULT now()
);
