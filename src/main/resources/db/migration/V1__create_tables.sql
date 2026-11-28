-- V1__create_tables.sql
-- First migration: tables for tenants, API keys and webhook endpoints.
-- Flyway runs this once. NEVER edit it after it has run; add V2__... instead.
-- TENANT: one customer (e.g. a bank)
CREATE TABLE tenant (
    id uuid PRIMARY KEY ,
    name text NOT NULL,
    rate_per_minute int NOT NULL DEFAULT 6000,       -- max events per minute this tenant may send
    created_at timestamptz NOT NULL DEFAULT now()
);

-- API_KEY: keys that sender apps use to call us
CREATE TABLE api_key (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant (id),
    name text NOT NULL,
    prefix text NOT NULL,
    key_hash bytea NOT NULL,
    active boolean NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT now(),
    last_used_at timestamptz,
    CONSTRAINT uq_api_key_prefix UNIQUE (prefix)
);
CREATE INDEX ix_api_key_tenant ON api_key (tenant_id);

-- ENDPOINT: the receiver's webhook URL
CREATE TABLE endpoint (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant (id),
    url text NOT NULL,
    event_types text[] NOT NULL,
    secret_enc bytea NOT NULL,
    state text NOT NULL DEFAULT 'ACTIVE',
    max_concurrency int NOT NULL DEFAULT 20,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_endpoint_state CHECK (state IN ('ACTIVE', 'PAUSED_BY_BREAKER', 'DISABLED'))
);
CREATE INDEX ix_endpoint_tenant_state ON endpoint (tenant_id, state);
