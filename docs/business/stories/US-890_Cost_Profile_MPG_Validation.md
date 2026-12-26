# US-890: Cost Profile MPG Accepts Any Value Above Zero

**Status:** DONE (deployed to production 2026-12-26; PR #139, `311dab97`; backend rev `freightclub-backend-00091-c57`, frontend rev `freightclub-frontend-00063-8c7`). BA Gate 1: decision given directly by Michael in chat, 2026-12-25. Open follow-up: authenticated live check of MPG 0.5 / 25 (saves) and 0 (400).
**Type:** BUG_FIX (production 500) + AC change to shipped US-730a-v2
**Scope flag:** `FULL_STACK_SCHEMA` (schema + backend validation + frontend schema; no new UI)
**Persona:** Trucker (owner-operator)
**Jira:** — (Jira MCP down 2026-12-25; to be created and mapped when it reconnects)

## Story

**As a** Trucker, **I want to** enter any miles-per-gallon figure above zero in my cost profile, **so that** my profile saves instead of failing, whatever my truck actually gets.

## Problem (verified in production logs, 2026-12-25)

`PUT /api/v1/carrier/cost-profile` returned HTTP 500 three times at ~22:39 UTC. Postgres rejected the insert with `carrier_cost_profiles_miles_per_gallon_check`. Three layers disagreed on the valid range:

| Layer | Before | Effect |
|---|---|---|
| Frontend (`costProfile.schemas.ts`) | MPG ≥ 1 | Lets 1 to 2.9 and anything over 12 through |
| Backend (`CostProfileWizardInput`) | no validation | No clean error |
| Database (`V20260427_1600`) | `CHECK (>= 3.0 AND <= 12.0)`, `DECIMAL(4,1)` | Rejects the row; user sees a generic 500 |

The exact value the user submitted is not in the logs; the constraint violation is.

## Business Rules

- BR-1: MPG must be greater than 0. There is no upper limit.
- BR-2: MPG of exactly 0 (or negative) is rejected. `calculateFuelCPM()` and `calculateFuelCostPerMile` treat 0 as "no data" and return a fuel cost of 0, which would silently show free fuel.
- BR-3: Up to 2 decimal places are stored (matches `users.miles_per_gallon NUMERIC(6,2)`). One decimal place would round a value like 0.04 to 0.0 and violate BR-1.
- BR-4: Invalid input returns HTTP 400 with a clear message, never a 500.

## Acceptance Criteria (Gherkin)

```gherkin
AC-1: Any value above zero saves
  Given a trucker submits the cost profile wizard
  When milesPerGallon is 0.5, 6.55 or 25
  Then the profile saves (HTTP 200)
  And the stored value keeps two decimal places (6.55 stays 6.55)

AC-2: Zero and negative values are rejected cleanly
  Given a trucker submits milesPerGallon of 0 or -1
  When the request reaches the backend
  Then the response is HTTP 400 with a message that MPG must be greater than 0
  And nothing is saved

AC-3: The wizard blocks invalid MPG before submit
  Given the wizard's MPG field holds 0 or a negative number
  When the trucker tries to continue
  Then the field shows "MPG must be greater than 0" and the request is not sent

AC-4: Existing profiles are unaffected
  Given profiles saved before this change (MPG between 3.0 and 12.0)
  When the migration runs
  Then their values are unchanged
```

## Out of Scope

- The legacy `users.miles_per_gallon` column and `UpdateProfileRequest` (profile page). Audit only; same validation can follow if it shows the same gap.
- Any upper-bound sanity warning (e.g. "MPG 25 looks high"). Not requested.

## Technical Notes (for the record; ARCHITECT sign-off: N/A, no new tables or RLS changes)

- Flyway migration replaces the CHECK constraint with `miles_per_gallon > 0` and widens the column to `NUMERIC(6,2)`. Idempotent DO-block pattern (INF-001). RLS on `carrier_cost_profiles` is unchanged.
- Backend: Bean Validation `@DecimalMin(value = "0", inclusive = false)` on `CostProfileWizardInput.milesPerGallon`, `@Valid` on the controller parameter. `GlobalExceptionHandler` already maps `MethodArgumentNotValidException` to 400.
- Frontend: `milesPerGallon: z.number().gt(0, 'MPG must be greater than 0')`.

## Field Contract Table

| UI Field | API Param | DB Column | Type | Required |
|---|---|---|---|---|
| MPG (wizard step 1) | `milesPerGallon` | `carrier_cost_profiles.miles_per_gallon` | NUMERIC(6,2), > 0 | Yes |

**ARCH sign-off:** N/A (no schema shape change beyond constraint and scale). **HFD sign-off:** N/A (validation message only, no layout change).

## Test Plan (RED first)

1. Backend controller test: 0 and -1 return 400; 0.5 and 25 return 200.
2. Backend repository test (real DB, migrations applied): 0.5, 6.55 and 25 persist; 6.55 round-trips unchanged; 0 is rejected by the database.
3. Frontend wizard/schema test: 0 and negative values block progress with the new message; 0.5 and 25 pass.
4. Full Pre-Test Protocol once before PR.
