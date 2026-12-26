# US-889: Cross-Tenant Write-Side RLS for the Trucker Load Lifecycle

**Status:** DESIGN_COMPLETE (BA Gate 1 APPROVED by Michael, 2026-12-26; ARCHITECT design written, awaiting CODER)
**Type:** BUG_FIX / SECURITY — production-breaking, surfaced as HIGH technical debt by US-858
**Priority:** P0
**Phase:** Cross
**Persona:** Trucker (primary), Shipper (must not regress)
**Depends On:** US-858 (DONE)
**Jira:** — (to be created and mapped when the Jira MCP reconnects)
**Scope flag:** `FULL_STACK_SCHEMA` (new Flyway migration, backend session-context change, new E2E coverage; no new UI)
**Origin:** `.claude/learnings.md` Technical Debt Ledger, HIGH, 2026-07-22 (US-858). Header comment in `V20260722_0100__Loads_Marketplace_Select_Visibility.sql` flags the same gap.

---

## Story

**As a** Trucker, **I want to** claim a load, upload its BOL/POD, mark it picked up and delivered, and see my own load afterward, **so that** the core marketplace flow works with database-level tenant isolation fully enforced, without weakening that isolation for anyone else.

## Problem

Shippers and truckers register as **separate tenants** (`AuthService#register` creates a tenant per `companyName`). Every load row carries the **shipper's** `tenant_id`. A trucker's request runs under the **trucker's** tenant context (`app.current_tenant`).

Since US-858 genuinely revoked `BYPASSRLS`, the policies on `loads`, `claims`, `load_events` and `load_documents` are enforced for real. Verified against the repo (2026-12-25):

| Table | Current policy | Source | Cross-tenant trucker effect |
|---|---|---|---|
| `loads` | SELECT: `tenant_id = current_tenant OR status = 'OPEN'`; INSERT/UPDATE/DELETE: `tenant_id = current_tenant` only | `V20260722_0100` | UPDATE rejected on claim, pickup, delivery. After claim the row is `CLAIMED`, not `OPEN`, so the trucker also loses SELECT visibility of their own load. |
| `claims` | `FOR ALL`, strict `tenant_id = current_tenant` | `V20260422_11` | `recordClaim` inserts with `tenant_id = load.getTenantId()` (the shipper's); WITH CHECK fails under the trucker's context. |
| `load_events` | `FOR ALL`, strict `tenant_id = current_tenant` | `V20260422_11` | `writeEvent` inserts with the shipper's `tenant_id`; same failure. |
| `load_documents` | `FOR ALL`, strict `tenant_id = current_tenant` | `V20260422_11` | BOL/POD upload by the trucker is blocked; `hasBolPhoto`/`hasPodPhoto` reads return nothing. |

This was masked from the start by the blanket `BYPASSRLS` grant (`V20260603_1000`). US-858 fixed only the loads SELECT side, the minimum its own CI gate needed, and left the rest open on purpose.

**Why it hasn't shown up yet:** `frontend/e2e/trucker-full-load-lifecycle.spec.ts` route-mocks every API call, so nothing exercises the real backend and real RLS. `bol-pickup-attestation.spec.ts` does not cover claim → delivery either. Nothing in CI hits this path.

**Expected failure in production:** the first real trucker who tries to claim a load gets an RLS violation (HTTP 500 or equivalent). Unverified until the RED tests below run; the table above is derived from the policy text and service code, not from a reproduced failure.

## Business Rules

- BR-1: A trucker may read and mutate a load only while they are its assigned trucker (`loads.trucker_id = <current user>`), or read it while it is `OPEN` (existing marketplace rule).
- BR-2: A trucker may create and read `claims`, `load_events` and `load_documents` rows for a load they are assigned to, even though the row's `tenant_id` is the shipper's.
- BR-3: The shipper's tenant retains full access to its own rows (no regression).
- BR-4: A trucker may **not** read or write rows for loads they are not assigned to (unless `OPEN` and read-only on `loads`). No new cross-tenant exposure.
- BR-5: Unbound or missing session context fails closed (no rows, no writes), matching the `TenantContextHolder` behavior from US-858 AC-4.
- BR-6: No restoration of `BYPASSRLS`, and no widening of any role grant.
- BR-8 (Gate 1, Q2): After assignment a trucker keeps **read** access to the load, its events and its documents permanently (earnings history, US-730g, US-736 tax export). **Write** access (status changes, uploads, events) exists only while the load is `CLAIMED` or `IN_TRANSIT`.
- BR-9 (Gate 1, Q3): "Assigned" read access covers every document attached to that load and its events, and nothing from the shipper's other loads.
- BR-7: A trucker can hold only **one active load** at a time (status `CLAIMED` or `IN_TRANSIT`). This is existing behavior in `LoadService#claimLoad` and must keep working once RLS is fixed: the active-load check reads the trucker's own loads, which belong to shipper tenants, so it depends on BR-1 to see them.

## Acceptance Criteria (Gherkin)

```gherkin
AC-1: Trucker can claim an OPEN load owned by another tenant
  Given a shipper tenant S owns an OPEN load L
  And a trucker T belongs to a different tenant
  When T claims L through the real backend with RLS enforced
  Then L becomes CLAIMED with trucker_id = T
  And a claim row and a CLAIMED load_event exist for L
  And no RLS violation is raised

AC-2: Trucker can see and progress their own claimed load
  Given T has claimed L
  When T fetches L, uploads a BOL photo, marks it picked up, uploads a POD photo and marks it delivered
  Then each call succeeds, L ends DELIVERED, and the PICKED_UP and DELIVERED events exist
  And T's "active load" check sees L (a second claim is refused while L is CLAIMED or IN_TRANSIT)

AC-2b: One active load at a time
  Given T holds a load in CLAIMED or IN_TRANSIT
  When T tries to claim another OPEN load
  Then the claim is refused with "You already have an active load"
  And the second load stays OPEN
  And once T's load is DELIVERED, T can claim again

AC-2c: Read access survives delivery (BR-8)
  Given T's load L is DELIVERED (or later SETTLED)
  When T fetches L, its events and its documents
  Then all are returned
  And T cannot upload documents, write events or change L's status

AC-3: Shipper tenant is unaffected
  Given S owns L and T has claimed it
  When S fetches L, its events, its documents and its claim
  Then S sees all of them, and S's existing create/update/delete flows on its own loads behave as before

AC-4: A trucker cannot touch loads they are not assigned to
  Given a second trucker T2 who is not assigned to L (and L is not OPEN)
  When T2 attempts to read, update, upload documents to, or write events/claims for L
  Then every attempt returns zero rows or is rejected, and L is unchanged

AC-5: Isolation holds fail-closed
  Given no tenant or user context is bound on the connection
  When any of loads, claims, load_events or load_documents is queried or written
  Then zero rows are returned and writes are rejected (extends TenantIsolationEnforcementTest)

AC-6: The full lifecycle is covered end to end against the real backend
  Given the Docker test environment with the non-superuser runtime role
  When the claim → BOL → pickup → POD → deliver flow runs through real API calls (not route mocks)
  Then it passes in CI, and would fail on main before this story's migration
```

## Out of Scope

- Payment/invoice tables (`createInvoice` runs in `markDelivered`, inside a try/catch that logs and continues). **Gate 1, Q4:** the ARCHITECT audit must check invoice creation, trucker ratings of the shipper, and direct assignment (US-708) for the same cross-tenant failure. Fix them here only if they fail the same way; otherwise file follow-ups. Specifically confirm whether a delivery under real RLS silently produces no invoice.
- Direct load assignment (`LoadAssignmentService`) and ratings tables: audit only, same rule.
- Any UI change.

## Gate 1 Decisions (2026-12-26)

Michael approved the recommended defaults for all seven questions:

| # | Question | Decision |
|---|---|---|
| Q1 | Urgency | Stays P0. Reproduce the failure first with failing tests. If production truckers are already blocked, treat as a hotfix. (No claim attempts appear in the last 3 days of production logs, so current impact is unknown.) |
| Q2 | Access after delivery | Permanent read, write only while CLAIMED or IN_TRANSIT (BR-8, AC-2c) |
| Q3 | Documents visible | All documents and events of the assigned load, nothing from other loads (BR-9) |
| Q4 | Invoices, ratings, direct assignment | Audit required; fix here only if they fail the same way, else follow-up stories |
| Q5 | One-active-load race | Test whether it reproduces; ARCHITECT decides the fix (likely a partial unique index on active loads per trucker) |
| Q6 | Shipper visibility | Unchanged; AC-3 is the guard |
| Q7 | Coverage-gate fix (`mvn clean test` vs `verify`) | Kept as a separate story |

## Open Questions for ARCHITECT

1. **User identity in session context.** The debt note proposes an `app.current_user` GUC set alongside `app.current_tenant` in `TenantAwareDataSource`/`TenantContextHolder`. Does `TenantContextHolder` already carry a user id at the point connections are acquired, or does it need adding? Confirm the SET LOCAL re-apply-after-commit path covers it.
2. **Policy shape.** Candidate: `tenant_id = current_tenant OR trucker_id = current_user` on `loads`, and the same via `EXISTS (SELECT 1 FROM loads ...)` on child tables. Watch for policy recursion and index cost; decide between a join-based policy and denormalizing `trucker_id` onto the child tables.
3. **Super User read role.** `V20260901_1200` touches these tables for `freightclub_super_user_read`; confirm the new policies leave that role's behavior unchanged.
4. **Idempotent migration.** Follow the INF-001 DO-block pattern. Replace policies per command (SELECT/INSERT/UPDATE/DELETE) rather than reintroducing `FOR ALL`.

## Test Plan (RED first)

0. Concurrency check on BR-7: the active-load check and the claim are separate steps, and the pessimistic lock is on the load row, not on the trucker. Two simultaneous claims of *different* loads by the same trucker may both pass the check. Test it; if it reproduces, ARCHITECT decides the fix (e.g. a partial unique index on `trucker_id` for active statuses) or defers it as its own story.
1. Write failing integration tests against the real RLS-enforced Docker env that reproduce each row of the table in Problem (confirms the failure is real before any fix).
2. Add the AC-4 negative cases first, so over-permissive policies fail the suite.
3. Add one real-backend Playwright spec for AC-6; keep the existing route-mocked spec as is.
4. Run the full Pre-Test Protocol once at the end (one targeted run per fix, per US-859 guidance).

## Governance

- **Tier:** A (security / data isolation). ARCHITECT design required; REVIEWER must check RLS policies and the no-new-exposure negative cases explicitly.
- **Gate 1 (BA):** ✅ APPROVED by Michael, 2026-12-26 (AC-1 to AC-6 incl. AC-2b and AC-2c; decisions above).
- **Gate 2 (ARCHITECT):** DONE. Design doc `docs/architecture/US-889_Cross_Tenant_Write_RLS_Design.md`. Adds invoices and bol_attestations to scope (same failure), a column-guard trigger, and a conditional unique index for BR-7.
- **Gate 3 (REVIEWER):** RLS audit, coverage (≥ 80% branch on touched classes), Console/Network guard on the new E2E.
- **Traceability:** Flyway migration `V2026MMDD_HHmm__Trucker_Cross_Tenant_Write_Policies.sql` (to be named at CODER stage). Related: US-857, US-858, `.claude/learnings.md` debt entry (mark RESOLVED on close).
- **Process tie-in:** also fix or consciously defer the open MEDIUM debt that `backend-tester` runs `mvn clean test`, so JaCoCo's 80% gate never executes. Keep that as a separate story unless ARCHITECT folds it in.

## Field Contract Table

| UI Field | API Param | DB Column | Type | Required |
|---|---|---|---|---|
| N/A — no UI or endpoint change | N/A | N/A (policy-only; possible `app.current_user` session setting, not a column) | N/A | N/A |

## Files in Scope

See the "Files in Scope" section of the design doc (`docs/architecture/US-889_Cross_Tenant_Write_RLS_Design.md`).
