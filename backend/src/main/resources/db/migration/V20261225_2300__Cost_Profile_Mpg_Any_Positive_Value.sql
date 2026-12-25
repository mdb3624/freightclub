-- US-890: carrier_cost_profiles.miles_per_gallon accepts any value above zero.
--
-- V20260427_1600 created the column as DECIMAL(4,1) with CHECK (>= 3.0 AND <= 12.0). The cost
-- profile wizard's frontend schema only required MPG >= 1 and the backend had no validation, so
-- any value outside 3.0-12.0 reached the database and surfaced as a generic HTTP 500
-- (production, 2026-12-25: PUT /api/v1/carrier/cost-profile, constraint
-- carrier_cost_profiles_miles_per_gallon_check).
--
-- Rule (BR-1/BR-2): MPG must be > 0, no upper limit. Zero stays invalid because fuel cost per
-- mile divides by MPG and the domain treats 0 as "no data" (free fuel).
-- Scale widened to NUMERIC(6,2) (matches users.miles_per_gallon): with one decimal place a value
-- such as 0.04 would round to 0.0 and violate the new constraint.
--
-- Idempotent (INF-001). Deliberately NO "EXCEPTION WHEN OTHERS" swallow: a failure here must stop
-- the migration loudly rather than leave the old 3.0-12.0 constraint silently in place.
DO $$
BEGIN
    ALTER TABLE freightclub.carrier_cost_profiles
        DROP CONSTRAINT IF EXISTS carrier_cost_profiles_miles_per_gallon_check;

    ALTER TABLE freightclub.carrier_cost_profiles
        ALTER COLUMN miles_per_gallon TYPE NUMERIC(6, 2);

    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'carrier_cost_profiles_miles_per_gallon_positive'
          AND conrelid = 'freightclub.carrier_cost_profiles'::regclass
    ) THEN
        ALTER TABLE freightclub.carrier_cost_profiles
            ADD CONSTRAINT carrier_cost_profiles_miles_per_gallon_positive
            CHECK (miles_per_gallon > 0);
    END IF;
END $$;
