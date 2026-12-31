# US-889 REVIEWER gate (PR #144), 2026-12-31

**Verdict: REJECTED (one hard gate), everything else passes.** Fix the mutation gate below, then re-review that item only.

## Hard gates
| Gate | Result | Evidence |
|---|---|---|
| CI status verified | PASS | `gh pr checks 144`: Backend, Frontend, E2E, Detect code changes, check-story-files all pass on `9db3e703` |
| Table security (RLS) | PASS | No new tables. Policies replaced on `loads`, `claims`, `load_events`, `load_documents`, `bol_attestations`, `invoices`, `load_ratings`; RLS stays enabled. All use `NULLIF(current_setting(..., true), '')`, so no context means no rows |
| Evidence screenshot | N/A | Story flag `FULL_STACK_SCHEMA`, "no new UI". Frontend diff is `data-testid` attributes only |
| E2E / console-network guard | PASS | `trucker-real-backend-lifecycle.spec.ts` runs the full lifecycle with no mocks; API 4xx/5xx and console-error guard armed after claim |
| New endpoints | PASS | None added |
| Mutation coverage (RLS and claim classes) | **FAIL** | See below |
| Sequential lock / traceability | FLAG | See below |

## Mutation gate (`-Pmutation-test`, targets overridden)
- `TenantAwareDataSource` + `TenantContextHolder`: 28/32 killed. **0 survivors on lines added by this PR.** 4 survivors are on pre-existing lines (`setTenantId` L62, `setAutoCommit` L78, `getConnection(u,p)` return, proxy lambda return). Non-blocking, file as debt.
- `LoadService` (unit tests only): survivors on lines this PR added or changed:
  - `markDelivered` L323: removing `loadRepository.flush()` survives.
  - `saveAssignment` L283: no coverage (constraint-name translation has no unit test).
  - `claimLoad` L272: removing `writeEvent` survives (pre-existing line, same method).
- These are killed in CI by `TruckerLifecycleRlsTest` and `TruckerActiveLoadRaceTest` (real Postgres), but the gate is measured on unit tests and a DB-only kill is not durable evidence.
- **Required to clear:** unit tests in `LoadServiceTest` that (a) verify `flush()` runs in `markDelivered` after the event write, (b) cover `saveAssignment` for the unique-index violation (maps to `LoadNotClaimableException`) and for any other violation (rethrown), (c) verify the CLAIMED event is written.

## Flags (not blocking)
1. **Scope drift not recorded.** The design's "Files in Scope" omits `RatingService`, `BolAttestationService`, migrations `V20261227_1100` and `_1200`, `LoadServiceTest`/`DocumentServiceTest`/`RatingServiceTest`, the race test, `TruckerLifecycleRlsTest`'s filename pattern, and the frontend `data-testid` edits. Ratings (tests labelled AC-7) were added at the user's request but there is no AC-7 in the story. LIBRARIAN to record (CHG or story update).
2. **Attestation audit row dropped.** `BolAttestationService` no longer writes `document_audit_log` CREATED for the attestation (it violated `fk_audit_document` on every pickup). The attestation row and the BOL's LOCKED audit event remain. Follow-up: decide how attestation events should be audited.
3. **State machine not enforced in the DB.** `loads_update` WITH CHECK admits CLAIMED/IN_TRANSIT/DELIVERED for the assigned trucker, so a direct SQL write could skip a step (for example CLAIMED to DELIVERED). The application enforces order; policies do not. Acceptable for this story, note as defence-in-depth debt.
4. **Style.** `LoadService.saveAssignment` uses a fully-qualified `DataIntegrityViolationException` and matches on a constraint name in the message; add an import. Matching on the message is brittle but is covered end to end by the race test.
5. **Pre-existing, found on the way:** `GET /loads/{id}` cache not evicted by board pickup/deliver; trucker load page requests documents/events for OPEN loads (404 under RLS, tolerated); trucker "ratings received" read gap; `load_assignments` policy (F7).

## Before deploy (unchanged)
- Run the duplicate-active-load query from `V20261227_1100` against production.
- User decision on keeping the column-guard trigger.
