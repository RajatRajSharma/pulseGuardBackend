-- V2__create_delivery_tables.sql
-- Delivery history tables. These grow FAST (millions of rows), so they are PARTITIONED:
-- one physical table per day, all looking like one table to the app.
-- Why: dropping an old day is instant, a DELETE of millions of rows is slow and bloats the table.

-- ---------- small safety checks on the V1 tables ----------
ALTER TABLE tenant   ADD CONSTRAINT ck_tenant_rate_positive       CHECK (rate_per_minute > 0);
ALTER TABLE endpoint ADD CONSTRAINT ck_endpoint_concurrency_positive CHECK (max_concurrency > 0);

-- ---------- DELIVERY: one event going to one endpoint ----------
-- No foreign keys on purpose: faster inserts at high volume, and history must survive when an endpoint is deleted.
CREATE TABLE delivery (
    id             uuid        NOT NULL,
    event_id       uuid        NOT NULL,
    endpoint_id    uuid        NOT NULL,
    tenant_id      uuid        NOT NULL,
    event_type     text        NOT NULL,
    payload        text        NOT NULL,                   -- raw JSON text, needed for replay and the payload viewer
    status         text        NOT NULL DEFAULT 'PENDING',
    attempt_count  int         NOT NULL DEFAULT 0,
    next_retry_at  timestamptz,
    created_at     timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (id, created_at),                          -- the partition column MUST be part of the primary key
    CONSTRAINT ck_delivery_status CHECK (status IN ('PENDING', 'DELIVERED', 'RETRYING', 'DLQ'))
) PARTITION BY RANGE (created_at);                         -- split rows into partitions by created_at

-- Indexes on the parent are created automatically on every partition.
CREATE INDEX ix_delivery_tenant_status_time ON delivery (tenant_id, status, created_at DESC);   -- dashboard list
CREATE INDEX ix_delivery_endpoint_time      ON delivery (endpoint_id, created_at DESC);          -- per-endpoint view

-- ---------- DELIVERY_ATTEMPT: every try of one delivery ----------
-- Partitioned by the DELIVERY's created_at (copied here), not by the attempt time.
-- Reason: a unique rule on a partitioned table must include the partition column. With the delivery's
-- (fixed) created_at we can still block a duplicate (delivery_id, attempt_no) when Kafka redelivers a message.
CREATE TABLE delivery_attempt (
    id                  uuid        NOT NULL,
    delivery_id         uuid        NOT NULL,
    delivery_created_at timestamptz NOT NULL,              -- same value as delivery.created_at
    attempt_no          int         NOT NULL,
    http_status         int,                               -- null when there was no HTTP reply (timeout, connection error)
    latency_ms          int,
    error_class         text,
    at                  timestamptz NOT NULL DEFAULT now(), -- when the attempt happened
    PRIMARY KEY (id, delivery_created_at),
    CONSTRAINT uq_attempt_delivery_no UNIQUE (delivery_id, attempt_no, delivery_created_at)
) PARTITION BY RANGE (delivery_created_at);

-- ---------- helper: create one day's partition ----------
-- A partition = a real table that holds only rows of one date range.
CREATE FUNCTION create_daily_partition(parent text, day date) RETURNS void AS $$
DECLARE
    from_ts timestamptz := day::timestamp AT TIME ZONE 'UTC';        -- day starts 00:00 UTC
BEGIN
    EXECUTE format(
        'CREATE TABLE IF NOT EXISTS %I PARTITION OF %I FOR VALUES FROM (%L) TO (%L)',
        parent || '_' || to_char(day, 'YYYYMMDD'),                   -- e.g. delivery_20261121
        parent,
        from_ts,
        from_ts + interval '1 day');
END;
$$ LANGUAGE plpgsql;

-- ---------- create partitions: yesterday .. 14 days ahead ----------
DO $$
BEGIN
    FOR i IN -1..14 LOOP
        PERFORM create_daily_partition('delivery',         current_date + i);
        PERFORM create_daily_partition('delivery_attempt', current_date + i);
    END LOOP;
END $$;

-- ---------- safety net: rows outside every daily partition land here instead of failing ----------
-- (A scheduled job that creates tomorrow's partition comes later. Until then this prevents insert errors.)
CREATE TABLE delivery_default         PARTITION OF delivery         DEFAULT;
CREATE TABLE delivery_attempt_default PARTITION OF delivery_attempt DEFAULT;
