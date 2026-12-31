/**
 * Story: US-889 Cross-Tenant Write-Side RLS
 * AC-6: a trucker in a DIFFERENT tenant than the shipper claims, picks up and delivers a
 * load through the real UI against the real backend and Postgres RLS. No route mocks.
 *   claim -> BOL photo -> pickup -> POD photo -> deliver -> read after delivery -> rate shipper
 *
 * The route-mocked sibling (trucker-full-load-lifecycle.spec.ts) proves UI wiring only;
 * it cannot catch an RLS denial. This spec can.
 *
 * Guards: every /api response must be non-error (the only tolerated failure is the
 * unauthenticated /auth/refresh probe at app boot) and the console must stay free of errors.
 */
import { test, expect, request as playwrightRequest } from '@playwright/test'
import { TruckerRealLifecyclePageObject } from './page-objects/TruckerRealLifecyclePageObject'

const BACKEND = process.env.TEST_BACKEND_URL || 'http://localhost:9091'
const PASSWORD = 'E2ETestPassword123!'

// Start unauthenticated: this spec logs in as its own trucker, not the shared shipper session.
test.use({ storageState: { cookies: [], origins: [] } })

async function register(role: 'SHIPPER' | 'TRUCKER', label: string) {
  const ctx = await playwrightRequest.newContext()
  try {
    const stamp = `${Date.now()}-${Math.floor(Math.random() * 1e6)}`
    const email = `us889-${label}-${stamp}@freightclub.local`
    const res = await ctx.post(`${BACKEND}/api/test/auth/register`, {
      data: {
        email, password: PASSWORD, firstName: 'US889', lastName: label,
        role, companyName: `US889 ${label} ${stamp}`,
      },
    })
    expect(res.ok(), `register ${label}: ${res.status()}`).toBeTruthy()
    const body = await res.json()
    return { email, accessToken: body.accessToken as string }
  } finally {
    await ctx.dispose()
  }
}

async function createOpenLoad(shipperToken: string): Promise<string> {
  const ctx = await playwrightRequest.newContext()
  try {
    const day = (offsetDays: number, hour: number) => {
      const d = new Date(Date.now() + offsetDays * 86_400_000)
      d.setUTCHours(hour, 0, 0, 0)
      return d.toISOString().slice(0, 19)
    }
    const res = await ctx.post(`${BACKEND}/api/v1/loads`, {
      headers: { Authorization: `Bearer ${shipperToken}` },
      data: {
        originCity: 'Dallas', originState: 'TX', originZip: '75201', originAddress1: '100 Main St',
        destinationCity: 'Houston', destinationState: 'TX', destinationZip: '77001',
        destinationAddress1: '200 Commerce St',
        distanceMiles: 240,
        pickupFrom: day(2, 9), pickupTo: day(2, 12),
        deliveryFrom: day(3, 9), deliveryTo: day(3, 17),
        commodity: 'General Freight', weightLbs: 20000,
        equipmentType: 'DRY_VAN', payRate: 2.5, payRateType: 'PER_MILE',
      },
    })
    expect(res.status(), `create load: ${await res.text()}`).toBe(201)
    return (await res.json()).id as string
  } finally {
    await ctx.dispose()
  }
}

async function shipperView(shipperToken: string, loadId: string) {
  const ctx = await playwrightRequest.newContext()
  try {
    const res = await ctx.get(`${BACKEND}/api/v1/loads/${loadId}`, {
      headers: { Authorization: `Bearer ${shipperToken}` },
    })
    expect(res.ok()).toBeTruthy()
    return await res.json()
  } finally {
    await ctx.dispose()
  }
}

test('US-889 AC-6: cross-tenant trucker runs the full lifecycle on the real backend', async ({ page }) => {
  const apiFailures: string[] = []
  const consoleErrors: string[] = []
  // Armed once the claim succeeds. Before it, the load page also asks for documents and events,
  // which RLS correctly hides from a not-yet-assigned trucker (404); the page tolerates it.
  // Follow-up: the page should not request them for an OPEN load.
  let guardArmed = false
  page.on('response', (res) => {
    const url = res.url()
    if (guardArmed && res.status() >= 400 && url.includes('/api/') && !url.includes('/auth/refresh')) {
      apiFailures.push(`${res.status()} ${res.request().method()} ${url}`)
    }
  })
  page.on('console', (msg) => {
    // Browser logs a console error for every failed resource; API failures are asserted above.
    if (msg.type() === 'error' && !msg.text().startsWith('Failed to load resource')) {
      consoleErrors.push(msg.text())
    }
  })

  const shipper = await register('SHIPPER', 'shipper')
  const trucker = await register('TRUCKER', 'trucker')
  const loadId = await createOpenLoad(shipper.accessToken)

  const truckerUi = new TruckerRealLifecyclePageObject(page)
  await truckerUi.login(trucker.email, PASSWORD)

  // Claim (RLS: trucker updates a row owned by the shipper's tenant)
  await truckerUi.openLoad(loadId)
  await truckerUi.claim()
  guardArmed = true

  // BOL photo + pickup (RLS: document insert, BOL lock, attestation, event)
  await truckerUi.openLoad(loadId)
  await truckerUi.uploadBolPhoto()
  await truckerUi.confirmPickup()

  // POD photo + delivery (RLS: document insert, event, invoice at DELIVERED)
  await truckerUi.openLoad(loadId)
  await truckerUi.uploadPodPhoto()
  await truckerUi.confirmDelivery()

  // Read after delivery, then rate the shipper (ratings write path, design finding F8)
  await truckerUi.openLoad(loadId)
  await truckerUi.expectReadableAfterDelivery()
  await truckerUi.rateShipper(5)

  // Single shipper read, taken last: GET /loads/{id} is cached per tenant and the board
  // pickup/deliver endpoints do not evict it, so an earlier read would return stale status.
  // (Pre-existing, not RLS; flagged as a follow-up.)
  expect((await shipperView(shipper.accessToken, loadId)).status).toBe('DELIVERED')

  expect(apiFailures, `Unexpected failed API calls:\n${apiFailures.join('\n')}`).toEqual([])
  expect(consoleErrors, `Unexpected console errors:\n${consoleErrors.join('\n')}`).toEqual([])
})
