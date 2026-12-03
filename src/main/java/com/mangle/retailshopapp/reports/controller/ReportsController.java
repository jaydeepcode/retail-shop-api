package com.mangle.retailshopapp.reports.controller;

import java.time.Clock;
import java.time.LocalDate;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mangle.retailshopapp.reports.DriftReportService;
import com.mangle.retailshopapp.reports.ReportService;
import com.mangle.retailshopapp.reports.model.response.BalanceSheetResponse;
import com.mangle.retailshopapp.reports.model.response.CustomerStatementResponse;
import com.mangle.retailshopapp.reports.model.response.DriftReportResponse;
import com.mangle.retailshopapp.reports.model.response.LedgerLineResponse;
import com.mangle.retailshopapp.reports.model.response.ProfitAndLossResponse;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * Endpoints 13 to 17 of design-ledger-api.md §1.4 — read-only, backend only
 * (next-session-s7-reports.md: no screen, no {@code /vouchers/**} change).
 *
 * <p>⚠ <b>ERRORS REACH THIS CONTROLLER ONLY BECAUSE IT IS NAMED IN
 * {@code RechargeExceptionHandler}'s {@code assignableTypes}.</b> Same
 * discipline as {@code AccountsController} and {@code VoucherController}: a
 * controller this advice does not name gets Spring's default error body — a
 * bare 500 with no {@code code} — for what should be a 404 or a 422.
 * {@code ReportsControllerErrorsTest} is the guard.
 *
 * <p>⚠ <b>AND {@code /reports/**} IS ROLE-GATED IN THIS SAME RELEASE</b>
 * (§3): {@code SecurityConfig} already carried the comment marking where this
 * line belonged, since the matcher could not be added before a controller
 * existed for it to match.
 */
@RestController
@RequestMapping("/reports")
@Validated
public class ReportsController {

    private final ReportService reports;
    private final DriftReportService driftReports;
    private final Clock clock;

    public ReportsController(ReportService reports, DriftReportService driftReports, Clock clock) {
        this.reports = reports;
        this.driftReports = driftReports;
        this.clock = clock;
    }

    /** #13 — 422 ({@code PNL_RANGE_BEFORE_OPENING}) if D does not exist, or {@code from} precedes it. */
    @GetMapping("/profit-and-loss")
    public ProfitAndLossResponse profitAndLoss(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String business) {

        return reports.profitAndLoss(from, to, business);
    }

    /** #14 — every account's balance as of a date; today when omitted. */
    @GetMapping("/balance-sheet")
    public BalanceSheetResponse balanceSheet(
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {

        return reports.balanceSheet(asOf == null ? LocalDate.now(clock) : asOf);
    }

    /** #15 — one account's running transaction list, newest first. 404 for an unknown code. */
    @GetMapping("/accounts/{accountCode}/ledger")
    public Page<LedgerLineResponse> accountLedger(
            @PathVariable String accountCode,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(200) int size) {

        return reports.accountLedger(accountCode, from, to, PageRequest.of(page, size));
    }

    /** #16 — one customer's cross-business net position and statement. 404 for an unknown id. */
    @GetMapping("/customers/{customerId}/statement")
    public CustomerStatementResponse customerStatement(
            @PathVariable int customerId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {

        return reports.customerStatement(customerId, from, to);
    }

    /** #17 — the six drift checks of design-ledger.md §6.4. Always 200. */
    @GetMapping("/drift")
    public DriftReportResponse drift() {
        return driftReports.report();
    }
}
