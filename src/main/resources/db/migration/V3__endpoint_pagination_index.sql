-- Index that matches the list query: WHERE tenant_id = ? ORDER BY created_at DESC, id DESC
CREATE INDEX ix_endpoint_tenant_created ON endpoint (tenant_id, created_at DESC, id DESC);
