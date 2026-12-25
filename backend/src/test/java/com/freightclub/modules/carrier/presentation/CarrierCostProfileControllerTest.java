package com.freightclub.modules.carrier.presentation;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.freightclub.dto.DieselPriceResponse;
import com.freightclub.modules.carrier.application.CarrierCostProfileService;
import com.freightclub.modules.carrier.application.CostProfileWizardInput;
import com.freightclub.modules.carrier.domain.CarrierCostProfile;
import com.freightclub.security.TenantContextHolder;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

// Feature: US-730a-v2 (Cost Profile Wizard Redesign)
// AC: GET returns null body when no profile exists (triggers wizard on frontend)
// AC: PUT upserts and returns derived RPM values
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CarrierCostProfileControllerTest {

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper objectMapper;
  @MockBean private CarrierCostProfileService service;

  private static RequestPostProcessor trucker(String id) {
    return authentication(new UsernamePasswordAuthenticationToken(
        id, null, List.of(new SimpleGrantedAuthority("ROLE_TRUCKER"))));
  }

  @BeforeEach
  void setTenantContext() {
    TenantContextHolder.setTenantId("tenant-1");
  }

  @AfterEach
  void clearTenantContext() {
    TenantContextHolder.clear();
  }

  @Test
  void getCostProfile_noProfile_returnsNullBody() throws Exception {
    when(service.getCostProfile("trucker-1")).thenReturn(null);

    mvc.perform(get("/api/v1/carrier/cost-profile").with(trucker("trucker-1")))
        .andExpect(status().isOk())
        .andExpect(result -> org.junit.jupiter.api.Assertions.assertEquals(
            "", result.getResponse().getContentAsString().replace("null", "")));
  }

  @Test
  void putCostProfile_upsertsAndReturnsDerivedValues() throws Exception {
    CarrierCostProfile saved =
        CarrierCostProfile.createNewWizard(
            "tenant-1", "trucker-1", "MIDWEST", new BigDecimal("6.5"),
            new BigDecimal("0.08"), new BigDecimal("1200"), new BigDecimal("600"),
            new BigDecimal("150"), 120000, new BigDecimal("2000"), 48);

    when(service.upsertWizardProfile(eq("trucker-1"), any(CostProfileWizardInput.class)))
        .thenReturn(saved);
    when(service.resolveDieselPrice(saved)).thenReturn(new BigDecimal("3.90"));

    String body =
        """
        {
          "dieselRegion": "MIDWEST",
          "milesPerGallon": 6.5,
          "additionalCostPerMile": 0.08,
          "truckPaymentMonthly": 1200,
          "insuranceMonthly": 600,
          "permitsMonthly": 150,
          "annualMiles": 120000,
          "weeklyIncomeGoal": 2000,
          "weeksWorkedPerYear": 48
        }
        """;

    mvc.perform(put("/api/v1/carrier/cost-profile").with(trucker("trucker-1"))
            .contentType("application/json")
            .content(body))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.dieselRegion").value("MIDWEST"))
        .andExpect(jsonPath("$.minRpm").value(1.675));
  }

  // Feature: US-890 (Cost Profile MPG Accepts Any Value Above Zero)
  // AC-1: any MPG above zero is accepted
  // AC-2: zero and negative MPG return 400 with a clear message, never 500
  private String wizardBody(String mpg) {
    return """
        {
          "dieselRegion": "MIDWEST",
          "milesPerGallon": %s,
          "additionalCostPerMile": 0.08,
          "truckPaymentMonthly": 1200,
          "insuranceMonthly": 600,
          "permitsMonthly": 150,
          "annualMiles": 120000,
          "weeklyIncomeGoal": 2000,
          "weeksWorkedPerYear": 48
        }
        """.formatted(mpg);
  }

  @Test
  void putCostProfile_mpgOfZero_returns400() throws Exception {
    mvc.perform(put("/api/v1/carrier/cost-profile").with(trucker("trucker-1"))
            .contentType("application/json").content(wizardBody("0")))
        .andExpect(status().isBadRequest());
    org.mockito.Mockito.verifyNoInteractions(service);
  }

  @Test
  void putCostProfile_negativeMpg_returns400() throws Exception {
    mvc.perform(put("/api/v1/carrier/cost-profile").with(trucker("trucker-1"))
            .contentType("application/json").content(wizardBody("-1")))
        .andExpect(status().isBadRequest());
    org.mockito.Mockito.verifyNoInteractions(service);
  }

  @Test
  void putCostProfile_smallAndLargeMpg_areAccepted() throws Exception {
    for (String mpg : new String[] {"0.5", "25"}) {
      CarrierCostProfile saved =
          CarrierCostProfile.createNewWizard(
              "tenant-1", "trucker-1", "MIDWEST", new BigDecimal(mpg),
              new BigDecimal("0.08"), new BigDecimal("1200"), new BigDecimal("600"),
              new BigDecimal("150"), 120000, new BigDecimal("2000"), 48);
      when(service.upsertWizardProfile(eq("trucker-1"), any(CostProfileWizardInput.class)))
          .thenReturn(saved);
      when(service.resolveDieselPrice(saved)).thenReturn(new BigDecimal("3.90"));

      mvc.perform(put("/api/v1/carrier/cost-profile").with(trucker("trucker-1"))
              .contentType("application/json").content(wizardBody(mpg)))
          .andExpect(status().isOk());
    }
  }
}
