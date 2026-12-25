import { describe, it, expect } from 'vitest'
import { costProfileWizardSchema } from '../costProfile.schemas'

// Feature: US-890 (Cost Profile MPG Accepts Any Value Above Zero)
// AC-1: any MPG above zero is valid (no upper limit)
// AC-3: zero and negative MPG are blocked with "MPG must be greater than 0"

const base = {
  dieselRegion: 'MIDWEST' as const,
  milesPerGallon: 6.5,
  additionalCostPerMile: 0.08,
  truckPaymentMonthly: 1200,
  insuranceMonthly: 600,
  permitsMonthly: 150,
  annualMiles: 120000,
  weeklyIncomeGoal: 2000,
  weeksWorkedPerYear: 48,
}

describe('costProfileWizardSchema milesPerGallon (US-890)', () => {
  it.each([0.5, 1, 2.9, 6.55, 12, 25, 100])('accepts %s', (mpg) => {
    expect(costProfileWizardSchema.safeParse({ ...base, milesPerGallon: mpg }).success).toBe(true)
  })

  it.each([0, -1, -6.5])('rejects %s with the greater-than-zero message', (mpg) => {
    const result = costProfileWizardSchema.safeParse({ ...base, milesPerGallon: mpg })
    expect(result.success).toBe(false)
    if (!result.success) {
      expect(result.error.issues[0].message).toBe('MPG must be greater than 0')
    }
  })
})
