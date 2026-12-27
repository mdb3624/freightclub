# US-889: Cross-Tenant Write-Side RLS for the Trucker Load Lifecycle: Architecture Design

**Role:** ARCHITECT | **Status:** DESIGN COMPLETE, awaiting REVIEWER pre-check, then CODER
**Story:** `docs/business/stories/US-889_Cross_Tenant_Write_Side_RLS.md` (Gate 1 approved)

## Input Acceptance Gate

| Check | Result |
|---|---|
| Unique ID | US-889 |
| AC count 2-5 | **Deviation:** 8 AC (AC-1, 2, 2b, 2c, 3, 4, 5, 6). Accepted: Gate 1 approved them, and they are one lifecycle verified in one test class. No AC dropped or merged. |
| Measurable | Yes (all Gherkin, observable DB/API outcomes) |
| Edge cases named | Yes (second trucker, unbound context, post-delivery, race) |
| No implementation in AC | Yes |
| No contradictions | None found |
| Fits 5 days | Yes: one migration, three small Java changes, tests. About 3 to 4 days. |
| Field Contract | N/A (policy-only, no UI or endpoint change) |

**Verdict: ACCEPT.** Story locked.

---

## Findings from the code audit (these change the design)

These were read from code, not reproduced. The RED tests in the Test Plan confirm each one before any fix.

| # | Finding | Evidence | Consequence |
|---|---|---|---|
| F1 | A user id is already carried per request, but never sent to Postgres. | `TenantContextHolder.setUserId/getCurrentUserId` exist and `JwtAuthenticationFilter` binds them. `TenantAwareDataSource` only issues `SET LOCAL app.current_tenant`. | Answers Open Question 1. Add `app.current_user_id`, same mechanism, no new plumbing. |
| F2 | **Hibernate insert ordering breaks the claim.** Hibernate's action queue runs INSERTs before UPDATEs at flush. In `claimLoad`, `save(load)` only queues the UPDATE, so the `claims` and `load_events` INSERTs execute while the load is still `OPEN` with `trucker_id` null. | `LoadService#claimLoad` lines 254-272. | A child-table policy that checks the load is assigned to me fails. The load UPDATE must be flushed first (`saveAndFlush`), and a test must prove the order. |
| F3 | **Failed invoice insert would poison the delivery.** `createInvoice` runs inside `markDelivered`'s transaction (`PaymentService` is class-level `@Transactional`, so it joins). `invoices_insert` requires `tenant_id = current_tenant` and the invoice carries the shipper's tenant. The `try/catch` cannot save the transaction: the RLS error surfaces at flush or commit, and the transaction is rollback-only. | `LoadService#markDelivered` 306-322, `V20260721_1407`. | Likely outcome is delivery failing outright, not "delivery succeeds with no invoice". RED test decides. Invoices are in scope (same failure). |
| F4 | `bol_attestations` has the same strict `FOR ALL` policy and is written by the trucker with the shipper's tenant at pickup (`BolAttestationService#recordAttestation`). | `V20260715_1100`. | In scope. Pickup fails before the status update. |
| F5 | **App-layer cross-tenant bug independent of RLS.** `DocumentService#requireAccessToLoad` looks the load up by the *caller's* tenant, so a trucker gets `LoadNotFoundException` for a load they are assigned to. | `DocumentService` lines 224-232. | Must use the RLS-governed lookup (`findByIdAndDeletedAtIsNull`) plus the explicit shipper/trucker check, like `requireAssignedLoad` already does. |
| F6 | `claims_tenant_isolation` and `load_documents_tenant_isolation` use `current_setting('app.current_tenant')` **without** `missing_ok`. With the setting never defined on the session it raises an error instead of returning zero rows. | `V20260422_11`, `V20260425_01`. | New policies use `current_setting(..., true)` and `NULLIF(..., '')`. AC-5 asserts "zero rows or rejected", both acceptable. |
| F7 | `load_assignments` policy reads `app.current_tenant_id` (a setting nobody sets) and falls back to `(SELECT id FROM tenants LIMIT 1)`. Effectively a policy on one arbitrary tenant. | `V20260527_1100` line 212. | **Not fixed here.** Different failure, unrelated to the trucker write path (assignment is shipper-driven). File a follow-up story, Tier A. |
| F8 | `load_ratings` has the strict policy. The trucker-rates-shipper write path was not traced. | `V20260422_11`. | Audit only per Gate 1 Q4. RED test decides; if it fails the same way, apply the same helper pattern in this story, else follow-up. |

---

## Design

### Session context

Add a second transaction-local setting, `app.current_user_id`, set exactly where `app.current_tenant` is set today:

- `TenantAwareDataSource#applyTenantContext`: after the tenant `SET LOCAL`, issue `SET LOCAL app.current_user_id = '<id>'` (escaped the same way) when `TenantContextHolder` has a user. It reapplies after `commit()` and `rollback()` through the existing wrapper, so the OSIV multi-transaction case (US-874/875) is covered with no extra code.
- `TenantContextHolder#setUserId`: also run `SET LOCAL` on an already-active transaction, mirroring `setTenantId` (same flush-first logic).
- `TenantContextHolder#clear`: also `RESET app.current_user_id`.
- Missing or blank user id: no setting is issued, and every policy below evaluates false (fail closed, BR-5).

The tenant stays mandatory. User id is only ever additive.

```mermaid
sequenceDiagram
    participant JWT as JwtAuthenticationFilter
    participant TCH as TenantContextHolder
    participant DS as TenantAwareDataSource
    participant PG as Postgres (freightclub_runtime, no BYPASSRLS)
    JWT->>TCH: setTenantId(trucker tenant), setUserId(trucker user)
    DS->>PG: SET LOCAL app.current_tenant = T
    DS->>PG: SET LOCAL app.current_user_id = U
    Note over PG: policies read both. After COMMIT/ROLLBACK the<br/>wrapper re-issues both for the next transaction.
    JWT->>TCH: clear() -> RESET both
```

### Policy shape (decision for Open Question 2)

**Join-based `EXISTS` on `loads`, not a denormalized `trucker_id` on child tables.** Reasons: no backfill and no new write path to keep in sync; `loads` already has `idx_loads_trucker` and a primary key on `id`; there is no recursion because `loads` policies never reference the child tables. The inner `loads` lookup runs under the `loads` SELECT policy, which now includes the trucker clause, so the subquery sees exactly the loads the caller is assigned to.

Two shared predicates, written once as SQL expressions in the migration (not functions, so the planner can inline them and the migration stays free of `SECURITY DEFINER`):

- `me` = `NULLIF(current_setting('app.current_user_id', true), '')`
- `tenant` = `NULLIF(current_setting('app.current_tenant', true), '')`

#### `loads`

| Cmd | USING | WITH CHECK |
|---|---|---|
| SELECT | `tenant_id = tenant OR status = 'OPEN' OR trucker_id = me` | n/a |
| INSERT | n/a | `tenant_id = tenant` (unchanged) |
| UPDATE | `tenant_id = tenant OR (status = 'OPEN' AND trucker_id IS NULL) OR (trucker_id = me AND status IN ('CLAIMED','IN_TRANSIT'))` | `tenant_id = tenant OR (trucker_id = me AND status IN ('CLAIMED','IN_TRANSIT','DELIVERED'))` |
| DELETE | `tenant_id = tenant` (unchanged) | n/a |

The `OPEN AND trucker_id IS NULL` branch is what lets `SELECT ... FOR UPDATE` and the claim UPDATE pass for a non-owner. The WITH CHECK then forces the resulting row to be assigned to the caller, so a trucker cannot "claim" a load for someone else, cannot reopen a load, and cannot move a load to `SETTLED` or `DISPUTED` (shipper-only transitions). `DELIVERED` is allowed in WITH CHECK only because the transition from `IN_TRANSIT` writes it.

**Column guard (defense in depth, because RLS cannot restrict columns).** The UPDATE policy lets a trucker write the whole row of a load they claim. A `BEFORE UPDATE` trigger on `loads` rejects any update where `OLD.tenant_id <> tenant` (i.e. a non-owner) that changes anything outside an allowlist: `status`, `trucker_id`, `picked_up_at`, `delivered_at`, `updated_at`. Implemented as `to_jsonb(NEW) - allowlist IS DISTINCT FROM to_jsonb(OLD) - allowlist` so new columns are protected by default. This stops a bug in any trucker endpoint from editing `pay_rate`, addresses, or `deleted_at` of another tenant's load. It is the one non-policy object in this design. If REVIEWER prefers fewer moving parts, the fallback is to rely on the service layer, with that residual risk written into the close-out; ARCHITECT recommendation is to keep the trigger.

#### `claims`, `load_events`, `load_documents`, `bol_attestations`

Replace each `FOR ALL` policy with per-command policies. Let `assigned(load_id)` = `EXISTS (SELECT 1 FROM freightclub.loads l WHERE l.id = <child>.load_id AND l.trucker_id = me)` and `assigned_active(load_id)` = the same with `AND l.status IN ('CLAIMED','IN_TRANSIT')`.

| Table | SELECT | INSERT (WITH CHECK) | UPDATE | DELETE |
|---|---|---|---|---|
| `claims` | tenant OR `trucker_id = me` | tenant OR (`trucker_id = me` AND assigned_active) | tenant only | tenant only |
| `load_events` | tenant OR assigned (BR-8, BR-9) | tenant OR (`actor_id = me` AND assigned_active) | tenant only | tenant only |
| `load_documents` | tenant OR assigned (BR-8, BR-9) | tenant OR (`uploaded_by = me` AND assigned_active) | tenant only | tenant only |
| `bol_attestations` | tenant OR (`trucker_id = me`; column name to confirm) | tenant OR (attesting trucker = me AND assigned_active) | tenant only | tenant only |

"tenant" above means `tenant_id = tenant`. Documents have a permanent read path after delivery (AC-2c) and no trucker write path after `DELIVERED` (assigned_active is false once the status changes).

Binding `actor_id`/`uploaded_by`/`trucker_id` to `me` stops a trucker forging a row in someone else's name on a load they do hold.

#### `invoices` (same failure as F3, in scope per Q4)

| Cmd | USING / WITH CHECK |
|---|---|
| SELECT | `(tenant_id = tenant OR trucker_user_id = me) AND deleted_at IS NULL` |
| INSERT | `tenant_id = tenant OR (trucker_user_id = me AND EXISTS (load l WHERE l.id = invoices.load_id AND l.trucker_id = me AND l.status = 'DELIVERED' AND l.tenant_id = invoices.tenant_id))` |
| UPDATE | unchanged (tenant only; payout and Stripe updates are shipper/system side) |

Invoices are created by the delivery transaction, so the load is already `DELIVERED` and flushed at that point. The `tenant_id = invoices.tenant_id` term ties the invoice to the load's real tenant. A trucker can read their own invoice, which they cannot today (the payout screens read invoices).

#### Unchanged by design

- `freightclub_super_user_read` is `BYPASSRLS`, read-only, column-granted. New policies do not apply to it. No change (answers Open Question 3). Add one assertion to the existing super-user test.
- `load_assignments`: see F7, follow-up.
- No role grant changes, no `BYPASSRLS` anywhere (BR-6). `freightclub_runtime` already holds the table privileges it needs.

### One active load (BR-7, AC-2b, Gate 1 Q5)

`claimLoad` checks "no active load" and then locks the *load* row, not the trucker. Two simultaneous claims of different loads by one trucker can both pass the check.

**Decision:** enforce in the database with a partial unique index, added by this story only if the race test reproduces it (expected):

`CREATE UNIQUE INDEX IF NOT EXISTS uq_loads_one_active_per_trucker ON freightclub.loads (trucker_id) WHERE trucker_id IS NOT NULL AND status IN ('CLAIMED','IN_TRANSIT') AND deleted_at IS NULL`

- `claimLoad` catches the resulting `DataIntegrityViolationException` and rethrows `LoadNotClaimableException("You already have an active load...")` (same message, same HTTP mapping).
- **Pre-deploy gate:** the index creation fails if a trucker already holds two active loads in production. Run the duplicate-check query (below) against prod before merge. If duplicates exist, stop and escalate to LIBRARIAN; do not wrap the migration in an exception swallow (the US-890 lesson).
- If the race does not reproduce in the test, drop the index from scope and record the result in the story.

```sql
SELECT trucker_id, count(*) FROM freightclub.loads
WHERE trucker_id IS NOT NULL AND status IN ('CLAIMED','IN_TRANSIT') AND deleted_at IS NULL
GROUP BY trucker_id HAVING count(*) > 1;
```

### Soft delete and tenancy

- Soft delete: no policy permits a trucker to set `deleted_at` (column guard) or DELETE. Child-table reads keep their existing `deleted_at IS NULL` filtering in the repositories.
- Multi-tenancy: shipper rows keep the shipper's `tenant_id`. The trucker is granted access by assignment, never by changing `tenant_id`. No cross-tenant join is introduced except the policy `EXISTS`, scoped to the caller's own assigned loads.

---

## Reuse Check

| Item | Result |
|---|---|
| Existing session-context mechanism (`TenantAwareDataSource`, `TenantContextHolder`) | Extended, not duplicated. |
| Domain services | None added. No new endpoints, no new user-facing capability. Search of `Story_Map.md` for other stories covering trucker claim/pickup/delivery RLS: only US-858 (SELECT side, DONE, referenced) and US-857. No duplicate. |
| Migration style | INF-001 DO-block, per-command policies, idempotent (`DROP POLICY IF EXISTS` then `CREATE`). **No `EXCEPTION WHEN OTHERS` swallow:** a failed policy migration must fail the deploy, not leave the table half-converted. (V20260722_0100 swallowed; this one must not.) |

---

## Application changes (design only, no code here)

| File | Change |
|---|---|
| `TenantAwareDataSource.java` | Apply `app.current_user_id` next to the tenant setting. |
| `TenantContextHolder.java` | `setUserId` applies to the active transaction; `clear` resets it. |
| `LoadService.java` `claimLoad` | `saveAndFlush` the load before `recordClaim`/`writeEvent` (F2). Translate the unique-index violation. |
| `DocumentService.java` `requireAccessToLoad` | Use the RLS-governed lookup (F5). |
| `V2026MMDD_HHmm__Trucker_Cross_Tenant_Write_Policies.sql` | Policies, column-guard trigger, unique index (conditional on race test). |

---

## Test Plan (RED first, real RLS)

All integration tests run as the non-superuser runtime role against the real RLS-enforced Postgres, with **two separate tenants** (shipper S, trucker T, second trucker T2). Existing tests that run as a superuser or with BYPASSRLS do not count.

| Test | Proves | Expected RED before migration |
|---|---|---|
| Claim an OPEN load of another tenant | AC-1, F2 | RLS violation on loads UPDATE (and after the policy alone, on claims INSERT order, until `saveAndFlush`) |
| Upload BOL, pickup, upload POD, deliver | AC-2, F3, F4, F5 | Fails at BOL upload or pickup |
| Delivery creates the invoice | F3 | Delivery fails or no invoice |
| Second claim while CLAIMED or IN_TRANSIT refused; allowed after DELIVERED | AC-2b | Cannot even reach this state before the fix |
| Two threads claim two different OPEN loads as the same trucker | BR-7 race (Q5) | Both succeed (confirms the index is needed) |
| Read load, events, documents after DELIVERED and SETTLED; writes rejected | AC-2c, BR-8, BR-9 | Reads return nothing |
| Shipper reads and writes everything as before | AC-3 | Passes before and after (guard) |
| T2 reads, updates, uploads, writes events or claims on L | AC-4 | Must be rejected before and after. Add first. |
| Trucker updates `pay_rate`, `tenant_id`, `deleted_at`, `status = SETTLED` on a held load | Column guard and WITH CHECK | Rejected after |
| Trucker inserts a `load_events` row with another user's `actor_id` | Forgery | Rejected after |
| No tenant or user bound: all four tables return zero rows, writes rejected | AC-5, BR-5, F6 | Extends `TenantIsolationEnforcementTest` |
| Tenant bound, user unbound | Fail closed on trucker branches | Zero trucker access |
| Two sequential `@Transactional` blocks in one request keep `app.current_user_id` (OSIV) | Reapply path | New unit test on the wrapper |
| `freightclub_super_user_read` still reads loads | Open Question 3 | Passes before and after |
| Ratings write path (F8) | Audit | Result recorded; fix here only if it fails the same way |
| Real-backend Playwright lifecycle with Console/Network guard | AC-6 | Fails on `main`, passes after |

Run order: write the tests, watch them fail against `main` (record the failures in the PR), add the migration and Java changes, rerun. One targeted run per fix; the full Pre-Test Protocol once at the end.

---

## Rollout and risk

| Risk | Mitigation |
|---|---|
| A policy typo locks out a persona in production | Per-command policies in one migration, applied first in the test env under real RLS. AC-3 and AC-4 cover both directions. |
| Unique index fails on existing data | Pre-deploy duplicate query (above). |
| Trigger rejects a legitimate shipper or system update | Trigger only fires when `OLD.tenant_id` differs from the caller's tenant; shipper updates are untouched. Covered by AC-3. |
| `EXISTS` policy cost on child tables | `loads.id` is the primary key; `idx_loads_trucker` covers `trucker_id`. Check `EXPLAIN` on the document list query during CODER. |
| Residual: a claim-branch UPDATE can write non-allowlisted columns if the trigger is dropped | Trigger recommended; fallback documented above. |

## Out of scope, follow-ups to file

- **F7** `load_assignments` policy reads an unset setting (Tier A, own story).
- Trucker delete or replace of their own uploaded documents (`DocumentService#isOwner` is tenant-only; behaves the same under BYPASSRLS as before, not a regression).
- `backend-tester` coverage gate (`mvn clean test` vs `verify`): already a separate story (Q7).

## Files in Scope (for the scope-guard hook)

```
backend/src/main/resources/db/migration/V2026*_Trucker_Cross_Tenant_Write_Policies.sql
backend/src/main/java/com/freightclub/config/TenantAwareDataSource.java
backend/src/main/java/com/freightclub/security/TenantContextHolder.java
backend/src/main/java/com/freightclub/service/LoadService.java
backend/src/main/java/com/freightclub/service/DocumentService.java
backend/src/test/java/com/freightclub/**/*TenantIsolation*
backend/src/test/java/com/freightclub/**/*CrossTenant*
backend/src/test/java/com/freightclub/config/TenantAwareDataSource*
frontend/e2e/trucker-real-backend-lifecycle.spec.ts
frontend/e2e/page-objects/**
docs/business/stories/US-889_Cross_Tenant_Write_Side_RLS.md
docs/architecture/US-889_Cross_Tenant_Write_RLS_Design.md
```

## Handoff

- **To REVIEWER (pre-check, optional):** policy table, column-guard trigger, the "no swallow" migration rule.
- **To CODER:** load `docs/roles/CODER.md` and run its Input Acceptance Gate first. Scope is `FULL_STACK_SCHEMA` with no UI, so no HFD artifact is required (no frontend file other than one E2E spec).
- **Open for Michael:** (1) approve keeping the column-guard trigger in scope; (2) run the duplicate-active-load query against production before the CODER stage merges.

---

## Implementation addendum (CODER findings, CI-confirmed)

Confirmed or corrected while building. Evidence: PR #144 CI runs.

| # | Result |
|---|---|
| F1 to F3 | Confirmed as designed. |
| F2 (INSERT before UPDATE) | Confirmed in principle; fixed with `saveAndFlush` in `claimLoad` and a `flush()` after the DELIVERED event in `markDelivered` (event must be written while IN_TRANSIT, invoice only once the row is DELIVERED; one flush orders both). |
| First failure was different | Before any policy change the claim failed with `LoadNotFound`, not an RLS violation: `SELECT ... FOR UPDATE` also applies the loads UPDATE policy, so the OPEN row was hidden. Covered by the `OPEN AND trucker_id IS NULL` branch. |
| F9 (new) | Pickup locks the shipper-generated BOL (`BolAttestationService#lockGeneratedBol`), an UPDATE on `load_documents`. Added a narrow trucker UPDATE policy: assigned and active, `BOL_GENERATED` only, unlocked to locked. |
| F10 (new, not RLS) | Pickup logged an audit event with the attestation id as `document_audit_log.document_id`, which has a foreign key to `load_documents`. That violated the FK on **every** pickup, independent of RLS. Mocked tests hid it. The call was removed; the attestation row and the BOL's own LOCKED audit event record the fact. |
| Column guard trigger | Fires only when a user context is present and the row belongs to another tenant, so migrations, the owner role and system jobs are unaffected. |
| One active load | The race reproduced in round 0 of CI before the index. Index lives in its own migration `V20261227_1100` so it can fail or be reverted independently. |
| F8 ratings, F7 `load_assignments` | Not touched. Ratings write path not traced; F7 remains a follow-up story. |
