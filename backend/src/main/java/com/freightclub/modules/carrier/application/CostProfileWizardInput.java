package com.freightclub.modules.carrier.application;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;

public record CostProfileWizardInput(
    String dieselRegion,
    @NotNull(message = "MPG is required")
    @DecimalMin(value = "0", inclusive = false, message = "MPG must be greater than 0")
    BigDecimal milesPerGallon,
    BigDecimal additionalCostPerMile,
    BigDecimal truckPaymentMonthly,
    BigDecimal insuranceMonthly,
    BigDecimal permitsMonthly,
    int annualMiles,
    BigDecimal weeklyIncomeGoal,
    int weeksWorkedPerYear) {}
