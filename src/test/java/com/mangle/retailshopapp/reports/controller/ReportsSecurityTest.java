package com.mangle.retailshopapp.reports.controller;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.mangle.retailshopapp.reports.DriftReportService;
import com.mangle.retailshopapp.reports.ReportService;
import com.mangle.retailshopapp.reports.model.response.DriftReportResponse;

import static org.mockito.ArgumentMatchers.any;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code /reports/**} is staff-only — asserted rather than assumed
 * (design-ledger-api.md §3), same discipline as {@code LedgerSecurityTest}
 * applies to {@code /vouchers/**} and {@code /config}.
 *
 * <p>§3 requires these paths to be "explicitly role-gated in the same release
 * that introduces them, not after", and {@code SecurityConfig} already
 * carried a comment marking exactly where the {@code /reports/**} matcher
 * belonged once a controller existed to match. This is that matcher's test.
 *
 * <p>The services are mocked so the "staff/owner get through" cases do not
 * depend on real MySQL-only SQL running against the H2 test schema — what
 * matters here is the security filter chain, not the report arithmetic.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("/reports/** is staff-only")
class ReportsSecurityTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private ReportService reportService;

    @MockBean
    private DriftReportService driftReportService;

    @Test
    @DisplayName("no token cannot read the drift report")
    void anonymousCannotReadDrift() throws Exception {
        mockMvc.perform(get("/reports/drift")).andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(username = "water-customer", authorities = {"ROLE_CUSTOMER"})
    @DisplayName("⚠ a water customer's token cannot read any report")
    void customerCannotReadReports() throws Exception {
        // The case §3 is actually about: ROLE_CUSTOMER is minted by the public
        // /customer/register path, and these endpoints expose cross-business
        // money positions a water customer must never see.
        mockMvc.perform(get("/reports/drift")).andExpect(status().isForbidden());
        mockMvc.perform(get("/reports/balance-sheet")).andExpect(status().isForbidden());
        mockMvc.perform(get("/reports/customers/1/statement")).andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(username = "staff", authorities = {"ROLE_USER"})
    @DisplayName("staff get through")
    void staffGetThrough() throws Exception {
        Mockito.when(driftReportService.report()).thenReturn(new DriftReportResponse(
                LocalDate.of(2026, 12, 1), List.of(), BigDecimal.ZERO.setScale(2),
                List.of(), List.of(), List.of(), List.of()));
        Mockito.when(reportService.balanceSheet(any()))
                .thenReturn(new com.mangle.retailshopapp.reports.model.response.BalanceSheetResponse(
                        LocalDate.of(2026, 12, 1), List.of()));

        mockMvc.perform(get("/reports/drift")).andExpect(status().isOk());
        mockMvc.perform(get("/reports/balance-sheet")).andExpect(status().isOk());
    }

    @Test
    @WithMockUser(username = "owner", authorities = {"ROLE_ADMIN", "ROLE_USER"})
    @DisplayName("the owner gets through")
    void ownerGetsThrough() throws Exception {
        Mockito.when(driftReportService.report()).thenReturn(new DriftReportResponse(
                null, List.of(), BigDecimal.ZERO.setScale(2), List.of(), List.of(), List.of(), List.of()));

        mockMvc.perform(get("/reports/drift")).andExpect(status().isOk());
    }
}
