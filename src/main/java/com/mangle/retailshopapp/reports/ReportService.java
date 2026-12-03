package com.mangle.retailshopapp.reports;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mangle.retailshopapp.accounting.repo.AccAccountRepository;
import com.mangle.retailshopapp.accounting.repo.AccBalanceRepository;
import com.mangle.retailshopapp.accounting.repo.AccVoucherLineRepository;
import com.mangle.retailshopapp.apierror.ErrorCode;
import com.mangle.retailshopapp.apierror.RechargeNotFoundException;
import com.mangle.retailshopapp.apierror.RechargeRuleViolationException;
import com.mangle.retailshopapp.customer.model.CustomerDetails;
import com.mangle.retailshopapp.customer.repo.CustomerDetailsRepository;
import com.mangle.retailshopapp.reports.model.response.BalanceSheetResponse;
import com.mangle.retailshopapp.reports.model.response.BalanceSheetResponse.AccountBalance;
import com.mangle.retailshopapp.reports.model.response.CustomerStatementResponse;
import com.mangle.retailshopapp.reports.model.response.CustomerStatementResponse.StatementLine;
import com.mangle.retailshopapp.reports.model.response.LedgerLineResponse;
import com.mangle.retailshopapp.reports.model.response.ProfitAndLossResponse;
import com.mangle.retailshopapp.reports.model.response.ProfitAndLossResponse.BusinessFigures;
import com.mangle.retailshopapp.settings.SettingService;

/**
 * Endpoints 13, 14, 15 and 16 of design-ledger-api.md §1.4 — the four reports
 * that read the ledger directly rather than checking it for drift (#17,
 * {@link DriftReportService}).
 */
@Service
public class ReportService {

    /**
     * {@code AR_WATER}, {@code AR_RECHARGE}, {@code AR_TICKET} and the
     * {@code ADV_*} accounts (§1.4's own list for endpoint 16) — every V21
     * {@code RECEIVABLES}/{@code ADVANCES} account there is today. There is
     * no {@code ADV_TICKET}: V21 and every migration since seed exactly these
     * five (confirmed against the migration directory, 2026-12-03).
     */
    static final Set<String> CROSS_BUSINESS_ACCOUNTS = Set.of(
            "AR_WATER", "AR_RECHARGE", "AR_TICKET", "ADV_WATER", "ADV_RECHARGE");

    private final AccVoucherLineRepository voucherLines;
    private final AccBalanceRepository balances;
    private final AccAccountRepository accounts;
    private final CustomerDetailsRepository customers;
    private final SettingService settings;

    public ReportService(AccVoucherLineRepository voucherLines, AccBalanceRepository balances,
                         AccAccountRepository accounts, CustomerDetailsRepository customers,
                         SettingService settings) {
        this.voucherLines = voucherLines;
        this.balances = balances;
        this.accounts = accounts;
        this.customers = customers;
        this.settings = settings;
    }

    // ==================================================================
    // #13 — GET /reports/profit-and-loss
    // ==================================================================

    /**
     * @throws RechargeRuleViolationException 422 if D does not exist yet, or
     *         if {@code from} precedes it — design-ledger.md §7.3: a pre-D
     *         figure would be invented, not reported, so it is refused rather
     *         than returned empty.
     */
    @Transactional(readOnly = true)
    public ProfitAndLossResponse profitAndLoss(LocalDate from, LocalDate to, String business) {
        LocalDate openingDate = settings.ledgerOpeningDate().orElseThrow(() ->
                new RechargeRuleViolationException(ErrorCode.PNL_RANGE_BEFORE_OPENING,
                        "The ledger has not been opened yet: no POST /accounts/opening-balances "
                                + "has run, so there is no D to report a profit and loss against. "
                                + "Turnover can be read from the existing sales screens; a P&L "
                                + "cannot be produced before the ledger is opened."));
        if (from.isBefore(openingDate)) {
            throw new RechargeRuleViolationException(ErrorCode.PNL_RANGE_BEFORE_OPENING,
                    "from " + from + " is before the ledger's opening date " + openingDate
                            + ". No expense or commission was ever recorded before D, so a profit "
                            + "and loss for that range would be invented rather than reported "
                            + "(design-ledger.md §7.3). Report turnover for that period instead.");
        }

        List<Object[]> rows = voucherLines.profitAndLoss(from, to, business);
        java.util.Map<String, BigDecimal> incomeByBusiness = new java.util.LinkedHashMap<>();
        java.util.Map<String, BigDecimal> expenseByBusiness = new java.util.LinkedHashMap<>();
        for (Object[] row : rows) {
            String businessCode = (String) row[0];
            String accountType = (String) row[1];
            BigDecimal amount = ((BigDecimal) row[2]).setScale(2);
            if ("INCOME".equals(accountType)) {
                incomeByBusiness.merge(businessCode, amount, BigDecimal::add);
            } else {
                expenseByBusiness.merge(businessCode, amount, BigDecimal::add);
            }
        }

        java.util.Set<String> businessCodes = new java.util.TreeSet<>();
        businessCodes.addAll(incomeByBusiness.keySet());
        businessCodes.addAll(expenseByBusiness.keySet());

        List<BusinessFigures> byBusiness = new java.util.ArrayList<>();
        BigDecimal totalIncome = BigDecimal.ZERO.setScale(2);
        BigDecimal totalExpense = BigDecimal.ZERO.setScale(2);
        for (String businessCode : businessCodes) {
            BigDecimal income = incomeByBusiness.getOrDefault(businessCode, BigDecimal.ZERO.setScale(2));
            BigDecimal expense = expenseByBusiness.getOrDefault(businessCode, BigDecimal.ZERO.setScale(2));
            byBusiness.add(new BusinessFigures(businessCode, income, expense, income.subtract(expense)));
            totalIncome = totalIncome.add(income);
            totalExpense = totalExpense.add(expense);
        }

        return new ProfitAndLossResponse(
                from, to, totalIncome, totalExpense, totalIncome.subtract(totalExpense), byBusiness);
    }

    // ==================================================================
    // #14 — GET /reports/balance-sheet
    // ==================================================================

    @Transactional(readOnly = true)
    public BalanceSheetResponse balanceSheet(LocalDate asOf) {
        List<AccountBalance> rows = balances.balancesAsOf(asOf).stream()
                .map(AccountBalance::from)
                .toList();
        return new BalanceSheetResponse(asOf, rows);
    }

    // ==================================================================
    // #15 — GET /reports/accounts/{accountCode}/ledger
    // ==================================================================

    /** @throws RechargeNotFoundException 404 for an unknown account code. */
    @Transactional(readOnly = true)
    public Page<LedgerLineResponse> accountLedger(String accountCode, LocalDate from, LocalDate to,
                                                  Pageable pageable) {
        if (!accounts.existsById(accountCode)) {
            throw new RechargeNotFoundException(ErrorCode.ACCOUNT_NOT_FOUND,
                    "No account " + accountCode + ".");
        }
        List<LedgerLineResponse> lines = voucherLines.accountLedger(accountCode, from, to, pageable)
                .stream().map(LedgerLineResponse::from).toList();
        long total = voucherLines.countAccountLedger(accountCode, from, to);
        return new PageImpl<>(lines, pageable, total);
    }

    // ==================================================================
    // #16 — GET /reports/customers/{customerId}/statement
    // ==================================================================

    /** @throws RechargeNotFoundException 404 for an unknown customer id. */
    @Transactional(readOnly = true)
    public CustomerStatementResponse customerStatement(int customerId, LocalDate from, LocalDate to) {
        CustomerDetails customer = customers.findByCustId(customerId).orElseThrow(() ->
                new RechargeNotFoundException(ErrorCode.CUSTOMER_NOT_FOUND,
                        "No customer " + customerId + "."));

        BigDecimal netPosition = voucherLines
                .netPosition(customerId, CROSS_BUSINESS_ACCOUNTS).setScale(2);
        List<StatementLine> lines = voucherLines
                .customerStatementLines(customerId, CROSS_BUSINESS_ACCOUNTS, from, to)
                .stream().map(StatementLine::from).toList();

        return new CustomerStatementResponse(
                customerId, fullName(customer), netPosition, lines);
    }

    private static String fullName(CustomerDetails c) {
        String joined = ((c.getFirstName() == null ? "" : c.getFirstName().trim()) + " "
                + (c.getLastName() == null ? "" : c.getLastName().trim())).trim();
        return joined.isEmpty() ? null : joined;
    }
}
