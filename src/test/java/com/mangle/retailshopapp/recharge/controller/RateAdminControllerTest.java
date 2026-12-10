package com.mangle.retailshopapp.recharge.controller;

import java.math.BigDecimal;
import java.time.LocalDate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.mangle.retailshopapp.accounting.LedgerPostingException;
import com.mangle.retailshopapp.apierror.OwnerApprovalRequiredException;
import com.mangle.retailshopapp.apierror.RateNotFoundException;
import com.mangle.retailshopapp.recharge.model.AccCommissionRate;
import com.mangle.retailshopapp.recharge.service.CommissionRateAdminService;
import com.mangle.retailshopapp.recharge.service.RechargeLedgerPostings;
import com.mangle.retailshopapp.recharge.service.RechargeLedgerPostings.RateCorrection;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The rate-admin endpoints' error wiring (next-session-rates-screen.md,
 * "Owner-only gating"). The service is mocked: what is under test is the HTTP
 * mapping from what {@code CommissionRateAdminService} throws to a status and
 * a {@code code} on the wire, not the gating logic itself — that is
 * {@code CommissionRateAdminServiceTest}'s job, against a real database and a
 * real {@code Authentication}.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("/recharge/rates - the write actions refuse anyone but the owner")
class RateAdminControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private CommissionRateAdminService rateAdmin;

    @MockBean
    private RechargeLedgerPostings ledgerPostings;

    @Test
    @WithMockUser(username = "staff", authorities = {"ROLE_USER"})
    @DisplayName("⚠ staff gets 422 OWNER_APPROVAL_REQUIRED, never 403 — a fresh token cannot fix this")
    void staffSupersedeIsRefused() throws Exception {
        when(rateAdmin.supersede(anyLong(), any(), any(), any(), any(), any()))
                .thenThrow(new OwnerApprovalRequiredException("supersede a commission rate"));

        mockMvc.perform(post("/recharge/rates/5/supersede")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"newRatePct\":3.5,\"closeDate\":\"2099-01-01\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("OWNER_APPROVAL_REQUIRED"))
                .andExpect(jsonPath("$.message")
                        .value("Only the owner's own login can supersede a commission rate."));
    }

    @Test
    @WithMockUser(username = "owner", authorities = {"ROLE_ADMIN", "ROLE_USER"})
    @DisplayName("the owner passes the gate; a rate that does not exist is a 404, not a 500")
    void ownerPassesGateThenNotFound() throws Exception {
        when(rateAdmin.supersede(anyLong(), any(), any(), any(), any(), any()))
                .thenThrow(new RateNotFoundException(999));

        mockMvc.perform(post("/recharge/rates/999/supersede")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"newRatePct\":3.5,\"closeDate\":\"2099-01-01\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RATE_NOT_FOUND"));
    }

    @Test
    @WithMockUser(username = "staff", authorities = {"ROLE_USER"})
    @DisplayName("reading the rate card is not gated - staff gets the list")
    void staffCanReadRates() throws Exception {
        AccCommissionRate rate = new AccCommissionRate();
        rate.setRateId(1L);
        rate.setOperatorCode("BIGTV");
        rate.setRouteCode("A1TOPUP");
        rate.setRatePct(new BigDecimal("0.000000"));
        rate.setEffectiveFrom(LocalDate.of(2026, 1, 1));
        when(rateAdmin.list(null, null)).thenReturn(java.util.List.of(rate));

        mockMvc.perform(get("/recharge/rates"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].operatorCode").value("BIGTV"))
                .andExpect(jsonPath("$[0].ratePct").value(0.0));
    }

    @Test
    @WithMockUser(username = "owner", authorities = {"ROLE_ADMIN", "ROLE_USER"})
    @DisplayName("a missing newRatePct is a 400, not a 500")
    void missingRateIsA400() throws Exception {
        mockMvc.perform(post("/recharge/rates/5/supersede")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"closeDate\":\"2099-01-01\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("newRatePct"));
    }

    @Test
    @WithMockUser(username = "owner", authorities = {"ROLE_ADMIN", "ROLE_USER"})
    @DisplayName("the correction endpoint reports what was actually posted")
    void correctionReportsWhatWasPosted() throws Exception {
        when(ledgerPostings.postRateCorrection(eq(7L), any(), any(), any(), any(), any()))
                .thenReturn(new RateCorrection(42L, "FLOAT_A1TOPUP", "INC_RCHG_COMM",
                        new BigDecimal("2.00"), LocalDate.of(2026, 12, 10)));

        mockMvc.perform(post("/recharge/rates/7/corrections")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"asOfDate\":\"2026-12-10\",\"note\":\"portal confirmed\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.voucherId").value(42))
                .andExpect(jsonPath("$.debitAccountCode").value("FLOAT_A1TOPUP"))
                .andExpect(jsonPath("$.amount").value(2.00));
    }

    @Test
    @WithMockUser(username = "owner", authorities = {"ROLE_ADMIN", "ROLE_USER"})
    @DisplayName("⚠ a BONUS_TOPUP rate's refusal arrives as a 422 with its sentence, not a 500")
    void bonusTopupRefusalArrivesAsA422() throws Exception {
        when(ledgerPostings.postRateCorrection(eq(1L), any(), any(), any(), any(), any()))
                .thenThrow(new LedgerPostingException(
                        "ARTL/DIRECT's margin is captured and checked at top-up time"));

        mockMvc.perform(post("/recharge/rates/1/corrections")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"asOfDate\":\"2026-12-10\",\"note\":\"note\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("LEDGER_POSTING_REFUSED"));
    }

    @Test
    @WithMockUser(username = "staff", authorities = {"ROLE_USER"})
    @DisplayName("⚠ staff gets 422 OWNER_APPROVAL_REQUIRED on the correction endpoint too")
    void staffCannotCorrect() throws Exception {
        when(ledgerPostings.postRateCorrection(anyLong(), any(), any(), any(), any(), any()))
                .thenThrow(new OwnerApprovalRequiredException("post a rate correction"));

        mockMvc.perform(post("/recharge/rates/7/corrections")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"asOfDate\":\"2026-12-10\",\"note\":\"note\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("OWNER_APPROVAL_REQUIRED"));
    }

    @Test
    @WithMockUser(username = "owner", authorities = {"ROLE_ADMIN", "ROLE_USER"})
    @DisplayName("a missing note is a 400 on the correction endpoint")
    void missingNoteIsA400() throws Exception {
        mockMvc.perform(post("/recharge/rates/7/corrections")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"asOfDate\":\"2026-12-10\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("note"));
    }
}
