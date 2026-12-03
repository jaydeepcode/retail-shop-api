package com.mangle.retailshopapp.reports.model.response;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Every account's balance as of a date, grouped by {@code REPORT_GROUP}
 * (endpoint 14, design-ledger-api.md §1.4).
 */
public record BalanceSheetResponse(LocalDate asOf, List<AccountBalance> accounts) {

    public record AccountBalance(
            String accountCode,
            String displayName,
            String accountType,
            String businessCode,
            String reportGroup,
            BigDecimal balance) {

        public static AccountBalance from(Object[] row) {
            return new AccountBalance(
                    (String) row[0],
                    (String) row[1],
                    (String) row[2],
                    (String) row[3],
                    (String) row[4],
                    ((BigDecimal) row[5]).setScale(2));
        }
    }
}
