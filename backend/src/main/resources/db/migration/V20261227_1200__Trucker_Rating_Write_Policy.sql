-- US-889 (design F8): a trucker rates the shipper of a load they delivered.
-- load_ratings rows carry the load's (shipper) tenant_id, so the old single
-- FOR ALL tenant-isolation policy refused the trucker's INSERT and hid the row from them.
--
-- Per-command policies, same shape as V20261227_1000:
--   SELECT : tenant, or the caller wrote the rating (rater_id = me)
--   INSERT : tenant, or the assigned trucker rating the load's shipper on a
--            DELIVERED/SETTLED load, as themselves, with the load's tenant
--   UPDATE / DELETE : tenant only (ratings are immutable for non-owners)
-- Missing settings read as NULL, so everything fails closed with no context bound.

DROP POLICY IF EXISTS load_ratings_tenant_isolation ON freightclub.load_ratings;
DROP POLICY IF EXISTS load_ratings_select ON freightclub.load_ratings;
DROP POLICY IF EXISTS load_ratings_insert ON freightclub.load_ratings;
DROP POLICY IF EXISTS load_ratings_update ON freightclub.load_ratings;
DROP POLICY IF EXISTS load_ratings_delete ON freightclub.load_ratings;

CREATE POLICY load_ratings_select ON freightclub.load_ratings
    FOR SELECT
    USING (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        OR rater_id = NULLIF(current_setting('app.current_user_id', true), '')
    );

CREATE POLICY load_ratings_insert ON freightclub.load_ratings
    FOR INSERT
    WITH CHECK (
        tenant_id = NULLIF(current_setting('app.current_tenant', true), '')
        OR (rater_id = NULLIF(current_setting('app.current_user_id', true), '')
            AND reviewer_role = 'TRUCKER'
            AND EXISTS (SELECT 1 FROM freightclub.loads l
                        WHERE l.id = load_ratings.load_id
                          AND l.tenant_id = load_ratings.tenant_id
                          AND l.trucker_id = NULLIF(current_setting('app.current_user_id', true), '')
                          AND l.shipper_id = load_ratings.ratee_id
                          AND l.status IN ('DELIVERED', 'SETTLED')))
    );

CREATE POLICY load_ratings_update ON freightclub.load_ratings
    FOR UPDATE
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), ''));

CREATE POLICY load_ratings_delete ON freightclub.load_ratings
    FOR DELETE
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), ''));
