CREATE TABLE ledger_record (id uuid PRIMARY KEY, reference text NOT NULL);
CREATE TABLE ledger_filing_projection (
    tenant_id text NOT NULL,
    filing_id text NOT NULL,
    request_id text NOT NULL,
    client_reference text NOT NULL,
    filing_due_at timestamptz NOT NULL,
    records_outstanding boolean NOT NULL,
    preparation_started boolean NOT NULL,
    state_version bigint NOT NULL DEFAULT 1 CHECK (state_version > 0),
    PRIMARY KEY (tenant_id, filing_id)
);
CREATE INDEX ledger_filing_outstanding ON ledger_filing_projection (tenant_id, filing_due_at, filing_id)
    WHERE records_outstanding;
CREATE TABLE ledger_filing_change (
    tenant_id text NOT NULL,
    intent_id uuid NOT NULL,
    filing_id text NOT NULL,
    change_kind text NOT NULL CHECK (change_kind IN ('RECORDS_RECEIVED', 'PREPARATION_STARTED')),
    received_at text,
    confirmed boolean,
    CHECK ((change_kind = 'RECORDS_RECEIVED' AND received_at IS NOT NULL AND confirmed IS NULL)
        OR (change_kind = 'PREPARATION_STARTED' AND received_at IS NULL AND confirmed IS NOT NULL)),
    applied boolean NOT NULL DEFAULT false,
    PRIMARY KEY (tenant_id, intent_id),
    FOREIGN KEY (tenant_id, filing_id) REFERENCES ledger_filing_projection(tenant_id, filing_id) ON DELETE CASCADE
);
GRANT SELECT ON ledger_filing_projection TO kernel_runtime;
GRANT SELECT, INSERT, UPDATE ON ledger_filing_projection TO kernel_worker;
GRANT SELECT, INSERT ON ledger_filing_change TO kernel_runtime;
GRANT SELECT, UPDATE, DELETE ON ledger_filing_change TO kernel_worker;
ALTER TABLE ledger_filing_projection ENABLE ROW LEVEL SECURITY;
ALTER TABLE ledger_filing_projection FORCE ROW LEVEL SECURITY;
ALTER TABLE ledger_filing_change ENABLE ROW LEVEL SECURITY;
ALTER TABLE ledger_filing_change FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON ledger_filing_projection
    USING (tenant_id = current_setting('kernel.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('kernel.tenant_id', true));
CREATE POLICY tenant_isolation ON ledger_filing_change
    USING (tenant_id = current_setting('kernel.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('kernel.tenant_id', true));
