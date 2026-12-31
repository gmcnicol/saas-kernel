CREATE TABLE parcel (
    tenant_id text NOT NULL,
    parcel_id text NOT NULL,
    packed boolean NOT NULL DEFAULT false,
    sent boolean NOT NULL DEFAULT false CHECK (NOT sent OR packed),
    state_version bigint NOT NULL DEFAULT 1 CHECK (state_version > 0),
    PRIMARY KEY (tenant_id, parcel_id)
);
CREATE TABLE shipment (
    tenant_id text NOT NULL,
    parcel_id text NOT NULL,
    intent_id uuid NOT NULL,
    tracking_code text NOT NULL,
    express boolean NOT NULL,
    applied boolean NOT NULL DEFAULT false,
    PRIMARY KEY (tenant_id, intent_id),
    FOREIGN KEY (tenant_id, parcel_id) REFERENCES parcel(tenant_id, parcel_id) ON DELETE CASCADE
);
GRANT SELECT ON parcel TO kernel_runtime;
GRANT SELECT, INSERT, UPDATE ON parcel TO kernel_worker;
GRANT SELECT, INSERT ON shipment TO kernel_runtime;
GRANT SELECT, UPDATE, DELETE ON shipment TO kernel_worker;
ALTER TABLE parcel ENABLE ROW LEVEL SECURITY;
ALTER TABLE parcel FORCE ROW LEVEL SECURITY;
ALTER TABLE shipment ENABLE ROW LEVEL SECURITY;
ALTER TABLE shipment FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON parcel
    USING (tenant_id = current_setting('kernel.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('kernel.tenant_id', true));
CREATE POLICY tenant_isolation ON shipment
    USING (tenant_id = current_setting('kernel.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('kernel.tenant_id', true));
