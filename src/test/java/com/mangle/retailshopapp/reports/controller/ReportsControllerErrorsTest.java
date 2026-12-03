package com.mangle.retailshopapp.reports.controller;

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

import com.mangle.retailshopapp.apierror.ErrorCode;
import com.mangle.retailshopapp.apierror.RechargeNotFoundException;
import com.mangle.retailshopapp.apierror.RechargeRuleViolationException;
import com.mangle.retailshopapp.reports.DriftReportService;
import com.mangle.retailshopapp.reports.ReportService;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ⚠ THE GUARD ON {@code RechargeExceptionHandler}'s {@code assignableTypes},
 * for {@code ReportsController} — same role {@code AccountsControllerErrorsTest}
 * and {@code VoucherControllerErrorsTest} play for their controllers.
 *
 * <p>Without {@code ReportsController} in that list, every case below arrives
 * as Spring's default error body instead: a bare 500 with no {@code code},
 * for what should be a 404 or a 422. The service throws the right exception
 * either way — nothing about adding a controller here prompts anyone to go
 * and amend the advice, which is exactly the failure mode S4 and S5 both
 * recorded once already.
 *
 * <p><b>Verified by reverting the annotation, 2026-12-03: all 3 tests fail</b>
 * — each errors out with "Request processing failed:
 * RechargeNotFoundException" / "...RuleViolationException" (MockMvc rethrows
 * what nothing handled, which on a real server is the bare 500). This is
 * recorded because a guard test that has never been watched to fail is not a
 * guard.
 *
 * <p>The services are mocked on purpose: what is under test is the wiring
 * from a thrown exception to an HTTP status and a {@code code} on the wire,
 * not the report arithmetic itself.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("A report's 404/422 arrives as a 404/422, carrying its code")
class ReportsControllerErrorsTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private ReportService reportService;

    @MockBean
    private DriftReportService driftReportService;

    @Test
    @WithMockUser(username = "staff", authorities = {"ROLE_USER"})
    @DisplayName("an unknown account on the ledger read is a 404 with a code, not a bare 500")
    void unknownAccount() throws Exception {
        Mockito.when(reportService.accountLedger(anyString(), any(), any(), any()))
                .thenThrow(new RechargeNotFoundException(ErrorCode.ACCOUNT_NOT_FOUND,
                        "No account BANK_NOPE."));

        mockMvc.perform(get("/reports/accounts/BANK_NOPE/ledger"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ErrorCode.ACCOUNT_NOT_FOUND.name()))
                .andExpect(jsonPath("$.traceId").exists());
    }

    @Test
    @WithMockUser(username = "staff", authorities = {"ROLE_USER"})
    @DisplayName("an unknown customer on the statement is a 404 with a code, not a bare 500")
    void unknownCustomer() throws Exception {
        Mockito.when(reportService.customerStatement(anyInt(), any(), any()))
                .thenThrow(new RechargeNotFoundException(ErrorCode.CUSTOMER_NOT_FOUND,
                        "No customer 999999."));

        mockMvc.perform(get("/reports/customers/999999/statement"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ErrorCode.CUSTOMER_NOT_FOUND.name()));
    }

    @Test
    @WithMockUser(username = "staff", authorities = {"ROLE_USER"})
    @DisplayName("a P&L refused for lacking D is a 422 with a code, not a bare 500")
    void pnlBeforeOpening() throws Exception {
        Mockito.when(reportService.profitAndLoss(any(), any(), any()))
                .thenThrow(new RechargeRuleViolationException(ErrorCode.PNL_RANGE_BEFORE_OPENING,
                        "The ledger has not been opened yet."));

        mockMvc.perform(get("/reports/profit-and-loss")
                        .param("from", "2026-01-01")
                        .param("to", "2026-12-01"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ErrorCode.PNL_RANGE_BEFORE_OPENING.name()));
    }
}
