-- US-889 (BR-7, AC-2b): a trucker can hold only one active load (CLAIMED or IN_TRANSIT).
-- LoadService#claimLoad checks this, then locks the LOAD row. The two steps are not atomic for
-- the trucker, so two simultaneous claims of DIFFERENT loads by one trucker can both pass the
-- check. This index makes the database the authority; claimLoad translates the violation.
--
-- DEPLOY GATE: creation fails if a trucker already holds two active loads. Run this against
-- production first and resolve any rows before merging:
--   SELECT trucker_id, count(*) FROM freightclub.loads
--   WHERE trucker_id IS NOT NULL AND status IN ('CLAIMED','IN_TRANSIT') AND deleted_at IS NULL
--   GROUP BY trucker_id HAVING count(*) > 1;
-- Deliberately no exception swallow: a failed index must fail the deploy.
CREATE UNIQUE INDEX IF NOT EXISTS uq_loads_one_active_per_trucker
    ON freightclub.loads (trucker_id)
    WHERE trucker_id IS NOT NULL
      AND status IN ('CLAIMED', 'IN_TRANSIT')
      AND deleted_at IS NULL;
