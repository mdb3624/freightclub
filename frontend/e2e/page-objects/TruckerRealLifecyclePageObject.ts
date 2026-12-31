import { Page, expect } from '@playwright/test'
import path from 'path'
import { fileURLToPath } from 'url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const TEST_IMAGE = path.join(__dirname, '..', 'fixtures', 'test-image.png')

// US-889 AC-6: drives the trucker side of a load lifecycle against the REAL backend
// (no route mocks). Selectors are data-testid only.
export class TruckerRealLifecyclePageObject {
  constructor(private readonly page: Page) {}

  async login(email: string, password: string) {
    await this.page.goto('/', { waitUntil: 'networkidle' })
    await this.page.getByTestId('header-login-btn').click()
    await expect(this.page.getByTestId('login-modal')).toBeVisible()
    await this.page.getByTestId('email-input').fill(email)
    await this.page.getByTestId('password-input').fill(password)
    await this.page.getByTestId('login-submit-btn').click()
    await this.page.waitForURL(/dashboard\/trucker/, { timeout: 30000 })
  }

  async openLoad(loadId: string) {
    await this.page.goto(`/trucker/loads/${loadId}`)
  }

  async claim() {
    const btn = this.page.getByTestId('claim-load-btn')
    await expect(btn).toBeEnabled({ timeout: 15000 })
    await btn.click()
    await expect(this.page).toHaveURL(/dashboard\/trucker/, { timeout: 15000 })
  }

  async uploadBolPhoto() {
    await expect(this.page.getByTestId('bol-required-notice')).toBeVisible({ timeout: 15000 })
    await expect(this.page.getByTestId('pickup-btn')).toBeDisabled()
    await this.page.getByTestId('bol-photo-input').setInputFiles(TEST_IMAGE)
    await expect(this.page.getByTestId('pickup-btn')).toBeEnabled({ timeout: 15000 })
  }

  async confirmPickup() {
    await this.page.getByTestId('pickup-btn').click()
    await this.page.getByTestId('confirm-action-btn').click()
    await expect(this.page).toHaveURL(/dashboard\/trucker/, { timeout: 15000 })
  }

  async uploadPodPhoto() {
    await expect(this.page.getByTestId('pod-required-notice')).toBeVisible({ timeout: 15000 })
    await expect(this.page.getByTestId('deliver-btn')).toBeDisabled()
    await this.page.getByTestId('pod-photo-input').setInputFiles(TEST_IMAGE)
    await expect(this.page.getByTestId('deliver-btn')).toBeEnabled({ timeout: 15000 })
  }

  async confirmDelivery() {
    await this.page.getByTestId('deliver-btn').click()
    await this.page.getByTestId('confirm-action-btn').click()
    await expect(this.page).toHaveURL(/dashboard\/trucker/, { timeout: 15000 })
  }

  // After delivery the trucker must still be able to read the load (select policy
  // follows trucker_id, not status) and is offered the shipper rating.
  async expectReadableAfterDelivery() {
    await expect(this.page.getByTestId('payment-status-card')).toBeVisible({ timeout: 15000 })
    await expect(this.page.getByTestId('rating-prompt')).toBeVisible({ timeout: 15000 })
  }

  async rateShipper(stars: 1 | 2 | 3 | 4 | 5) {
    await this.page.getByTestId(`star-${stars}`).click()
    await this.page.getByTestId('rating-submit-btn').click()
    await expect(this.page.getByTestId('rating-confirmation')).toBeVisible({ timeout: 15000 })
  }
}
