package com.mangle.retailshopapp.recharge.controller;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;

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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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
    @WithMockUser(username = "staff", authorities = {"ROLE_USER"})
    @DisplayName("correctable and a posted correction are read from RechargeLedgerPostings, not guessed")
    void listShowsCorrectableAndAnyPostedCorrection() throws Exception {
        AccCommissionRate txnRate = new AccCommissionRate();
        txnRate.setRateId(7L);
        txnRate.setOperatorCode("BSNL");
        txnRate.setRouteCode("A1TOPUP");
        txnRate.setRatePct(new BigDecimal("3.000000"));
        txnRate.setEffectiveFrom(LocalDate.of(2026, 1, 1));
        txnRate.setEffectiveTo(LocalDate.of(2026, 12, 11));

        AccCommissionRate bonusTopupRate = new AccCommissionRate();
        bonusTopupRate.setRateId(1L);
        bonusTopupRate.setOperatorCode("ARTL");
        bonusTopupRate.setRouteCode("DIRECT");
        bonusTopupRate.setRatePct(new BigDecimal("3.000000"));
        bonusTopupRate.setEffectiveFrom(LocalDate.of(2026, 1, 1));

        when(rateAdmin.list(null, null)).thenReturn(java.util.List.of(txnRate, bonusTopupRate));
        when(ledgerPostings.isCorrectable(txnRate)).thenReturn(true);
        when(ledgerPostings.isCorrectable(bonusTopupRate)).thenReturn(false);
        when(ledgerPostings.findPostedCorrection(7L)).thenReturn(Optional.of(
                new RechargeLedgerPostings.PostedCorrection(42L, new BigDecimal("2.00"),
                        LocalDate.of(2026, 12, 10))));

        mockMvc.perform(get("/recharge/rates"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].correctable").value(true))
                .andExpect(jsonPath("$[0].correctionVoucherId").value(42))
                .andExpect(jsonPath("$[0].correctionAmount").value(2.00))
                .andExpect(jsonPath("$[0].correctionAsOfDate").value("2026-12-10"))
                .andExpect(jsonPath("$[1].correctable").value(false))
                .andExpect(jsonPath("$[1].correctionVoucherId").doesNotExist());
    }

    @Test
    @WithMockUser(username = "staff", authorities = {"ROLE_USER"})
    @DisplayName("an open row's correction is never looked up - it cannot have one yet")
    void openRowSkipsTheCorrectionLookupEntirely() throws Exception {
        AccCommissionRate open = new AccCommissionRate();
        open.setRateId(16L);
        open.setOperatorCode("BSNL");
        open.setRouteCode("A1TOPUP");
        open.setRatePct(new BigDecimal("5.000000"));
        open.setEffectiveFrom(LocalDate.of(2026, 12, 11));
        when(rateAdmin.list(null, null)).thenReturn(java.util.List.of(open));

        mockMvc.perform(get("/recharge/rates"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].correctionVoucherId").doesNotExist());

        verify(ledgerPostings, never()).findPostedCorrection(anyLong());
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
