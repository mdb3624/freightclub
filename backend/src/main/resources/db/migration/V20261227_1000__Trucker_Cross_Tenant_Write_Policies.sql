-- US-889: cross-tenant write-side RLS for the trucker load lifecycle.
-- Design: docs/architecture/US-889_Cross_Tenant_Write_RLS_Design.md
--
-- Shippers and truckers are separate tenants and every load row carries the SHIPPER's
-- tenant_id. Since US-858 revoked BYPASSRLS the old strictly-tenant-scoped policies reject
-- every trucker claim, pickup, document upload and delivery. This migration grants a trucker
-- access to the rows of loads ASSIGNED to them, using a second transaction-local setting
-- (app.current_user_id, applied by TenantAwareDataSource next to app.current_tenant).
--
-- Rules (design BR-1..BR-9):
--   * read: permanent, for every load assigned to the caller (earnings history survives delivery)
--   * write: only while the load is CLAIMED or IN_TRANSIT
--   * a row written by a trucker must carry the trucker's own id (no forged actor)
--   * unset or blank context fails closed
--
-- Deliberately NO "EXCEPTION WHEN OTHERS" swallow: a half-applied policy migration must fail
-- the deploy, not leave a table converted halfway (V20260722_0100 swallowed errors).
-- No BYPASSRLS, no new role grants (BR-6).

-- ---------------------------------------------------------------- loads

DROP POLICY IF EXISTS loads_select ON freightclub.loads;
CREATE POLICY loads_select ON freightclub.loads
    FOR SELECT
    USING (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        OR status = 'OPEN'
        OR trucker_id = NULLIF(current_setting('app.current_user_id', true), '')
    );

DROP POLICY IF EXISTS loads_update ON freightclub.loads;
CREATE POLICY loads_update ON freightclub.loads
    FOR UPDATE
    USING (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        -- claiming: any trucker may touch an unassigned OPEN load (also what SELECT ... FOR UPDATE needs)
        OR (status = 'OPEN' AND trucker_id IS NULL)
        -- progressing: only the assigned trucker, only while the load is active
        OR (trucker_id = NULLIF(current_setting('app.current_user_id', true), '')
            AND status IN ('CLAIMED', 'IN_TRANSIT'))
    )
    WITH CHECK (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        -- the resulting row must be assigned to the caller and in a trucker-reachable status
        OR (trucker_id = NULLIF(current_setting('app.current_user_id', true), '')
            AND status IN ('CLAIMED', 'IN_TRANSIT', 'DELIVERED'))
    );

-- RLS cannot restrict columns. When a trucker (user context present) updates a load that
-- belongs to ANOTHER tenant, only assignment and progress columns may change. The
-- allowlist is subtractive on the whole row, so any column added later is protected by default.
CREATE OR REPLACE FUNCTION freightclub.loads_non_owner_column_guard() RETURNS trigger AS $fn$
BEGIN
    IF NULLIF(current_setting('app.current_user_id', true), '') IS NOT NULL
       AND OLD.tenant_id IS DISTINCT FROM NULLIF(current_setting('app.current_tenant', true), '') THEN
        IF (to_jsonb(NEW) - ARRAY['status', 'trucker_id', 'picked_up_at', 'delivered_at', 'updated_at'])
           IS DISTINCT FROM
           (to_jsonb(OLD) - ARRAY['status', 'trucker_id', 'picked_up_at', 'delivered_at', 'updated_at']) THEN
            RAISE EXCEPTION 'US-889: a non-owner may only change status, assignment and progress timestamps of a load'
                USING ERRCODE = '42501';
        END IF;
    END IF;
    RETURN NEW;
END;
$fn$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS loads_non_owner_column_guard ON freightclub.loads;
CREATE TRIGGER loads_non_owner_column_guard
    BEFORE UPDATE ON freightclub.loads
    FOR EACH ROW EXECUTE FUNCTION freightclub.loads_non_owner_column_guard();

-- ---------------------------------------------------------------- claims

DROP POLICY IF EXISTS claims_tenant_isolation ON freightclub.claims;
DROP POLICY IF EXISTS claims_select ON freightclub.claims;
DROP POLICY IF EXISTS claims_insert ON freightclub.claims;
DROP POLICY IF EXISTS claims_update ON freightclub.claims;
DROP POLICY IF EXISTS claims_delete ON freightclub.claims;

CREATE POLICY claims_select ON freightclub.claims
    FOR SELECT
    USING (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        OR trucker_id = NULLIF(current_setting('app.current_user_id', true), '')
    );

CREATE POLICY claims_insert ON freightclub.claims
    FOR INSERT
    WITH CHECK (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        OR (trucker_id = NULLIF(current_setting('app.current_user_id', true), '')
            AND EXISTS (SELECT 1 FROM freightclub.loads l
                        WHERE l.id = claims.load_id
                          AND l.trucker_id = NULLIF(current_setting('app.current_user_id', true), '')
                          AND l.status IN ('CLAIMED', 'IN_TRANSIT')))
    );

CREATE POLICY claims_update ON freightclub.claims
    FOR UPDATE
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), ''));

CREATE POLICY claims_delete ON freightclub.claims
    FOR DELETE
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), ''));

-- ---------------------------------------------------------------- load_events

DROP POLICY IF EXISTS load_events_tenant_isolation ON freightclub.load_events;
DROP POLICY IF EXISTS load_events_select ON freightclub.load_events;
DROP POLICY IF EXISTS load_events_insert ON freightclub.load_events;
DROP POLICY IF EXISTS load_events_update ON freightclub.load_events;
DROP POLICY IF EXISTS load_events_delete ON freightclub.load_events;

CREATE POLICY load_events_select ON freightclub.load_events
    FOR SELECT
    USING (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        OR EXISTS (SELECT 1 FROM freightclub.loads l
                   WHERE l.id = load_events.load_id
                     AND l.trucker_id = NULLIF(current_setting('app.current_user_id', true), ''))
    );

CREATE POLICY load_events_insert ON freightclub.load_events
    FOR INSERT
    WITH CHECK (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        OR (actor_id = NULLIF(current_setting('app.current_user_id', true), '')
            AND EXISTS (SELECT 1 FROM freightclub.loads l
                        WHERE l.id = load_events.load_id
                          AND l.trucker_id = NULLIF(current_setting('app.current_user_id', true), '')
                          AND l.status IN ('CLAIMED', 'IN_TRANSIT')))
    );

CREATE POLICY load_events_update ON freightclub.load_events
    FOR UPDATE
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), ''));

CREATE POLICY load_events_delete ON freightclub.load_events
    FOR DELETE
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), ''));

-- ---------------------------------------------------------------- load_documents

DROP POLICY IF EXISTS load_documents_tenant_isolation ON freightclub.load_documents;
DROP POLICY IF EXISTS load_documents_select ON freightclub.load_documents;
DROP POLICY IF EXISTS load_documents_insert ON freightclub.load_documents;
DROP POLICY IF EXISTS load_documents_update ON freightclub.load_documents;
DROP POLICY IF EXISTS load_documents_delete ON freightclub.load_documents;

CREATE POLICY load_documents_select ON freightclub.load_documents
    FOR SELECT
    USING (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        OR EXISTS (SELECT 1 FROM freightclub.loads l
                   WHERE l.id = load_documents.load_id
                     AND l.trucker_id = NULLIF(current_setting('app.current_user_id', true), ''))
    );

CREATE POLICY load_documents_insert ON freightclub.load_documents
    FOR INSERT
    WITH CHECK (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        OR (uploaded_by = NULLIF(current_setting('app.current_user_id', true), '')
            AND EXISTS (SELECT 1 FROM freightclub.loads l
                        WHERE l.id = load_documents.load_id
                          AND l.trucker_id = NULLIF(current_setting('app.current_user_id', true), '')
                          AND l.status IN ('CLAIMED', 'IN_TRANSIT')))
    );

-- Pickup locks the shipper-generated BOL (BolAttestationService#lockGeneratedBol). The assigned
-- trucker may do exactly that and nothing else to a document: unlocked -> locked, BOL_GENERATED only.
CREATE POLICY load_documents_update ON freightclub.load_documents
    FOR UPDATE
    USING (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        OR (document_type = 'BOL_GENERATED'
            AND locked = FALSE
            AND EXISTS (SELECT 1 FROM freightclub.loads l
                        WHERE l.id = load_documents.load_id
                          AND l.trucker_id = NULLIF(current_setting('app.current_user_id', true), '')
                          AND l.status IN ('CLAIMED', 'IN_TRANSIT')))
    )
    WITH CHECK (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        OR (document_type = 'BOL_GENERATED' AND locked = TRUE)
    );

CREATE POLICY load_documents_delete ON freightclub.load_documents
    FOR DELETE
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), ''));

-- ---------------------------------------------------------------- bol_attestations

DROP POLICY IF EXISTS bol_attestations_tenant_isolation ON freightclub.bol_attestations;
DROP POLICY IF EXISTS bol_attestations_select ON freightclub.bol_attestations;
DROP POLICY IF EXISTS bol_attestations_insert ON freightclub.bol_attestations;
DROP POLICY IF EXISTS bol_attestations_update ON freightclub.bol_attestations;
DROP POLICY IF EXISTS bol_attestations_delete ON freightclub.bol_attestations;

CREATE POLICY bol_attestations_select ON freightclub.bol_attestations
    FOR SELECT
    USING (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        OR trucker_id = NULLIF(current_setting('app.current_user_id', true), '')
    );

CREATE POLICY bol_attestations_insert ON freightclub.bol_attestations
    FOR INSERT
    WITH CHECK (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        OR (trucker_id = NULLIF(current_setting('app.current_user_id', true), '')
            AND EXISTS (SELECT 1 FROM freightclub.loads l
                        WHERE l.id = bol_attestations.load_id
                          AND l.trucker_id = NULLIF(current_setting('app.current_user_id', true), '')
                          AND l.status IN ('CLAIMED', 'IN_TRANSIT')))
    );

CREATE POLICY bol_attestations_update ON freightclub.bol_attestations
    FOR UPDATE
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), ''));

CREATE POLICY bol_attestations_delete ON freightclub.bol_attestations
    FOR DELETE
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), ''));

-- ---------------------------------------------------------------- invoices

DROP POLICY IF EXISTS invoices_select ON freightclub.invoices;
CREATE POLICY invoices_select ON freightclub.invoices
    FOR SELECT
    USING (
        (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
         OR trucker_user_id = NULLIF(current_setting('app.current_user_id', true), ''))
        AND deleted_at IS NULL
    );

-- Created inside the delivery transaction, after the load row is DELIVERED.
DROP POLICY IF EXISTS invoices_insert ON freightclub.invoices;
CREATE POLICY invoices_insert ON freightclub.invoices
    FOR INSERT
    WITH CHECK (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        OR (trucker_user_id = NULLIF(current_setting('app.current_user_id', true), '')
            AND EXISTS (SELECT 1 FROM freightclub.loads l
                        WHERE l.id = invoices.load_id
                          AND l.tenant_id = invoices.tenant_id
                          AND l.trucker_id = NULLIF(current_setting('app.current_user_id', true), '')
                          AND l.status = 'DELIVERED'))
    );
