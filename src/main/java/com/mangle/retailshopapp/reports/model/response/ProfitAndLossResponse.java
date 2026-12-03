package com.mangle.retailshopapp.reports.model.response;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Income less expense, per business and combined (endpoint 13,
 * design-ledger-api.md §1.4, FRD §8.4).
 *
 * <p>Never produced for a range starting before D — that is a 422
 * ({@code PNL_RANGE_BEFORE_OPENING}), not an empty instance of this record. An
 * empty P&L would read as "zero profit", and design-ledger.md §7.3 is explicit
 * that no pre-D figure may be offered, invented or implied.
 */
public record ProfitAndLossResponse(
        LocalDate from,
        LocalDate to,
        BigDecimal totalIncome,
        BigDecimal totalExpense,
        BigDecimal netProfit,
        List<BusinessFigures> byBusiness) {

    public record BusinessFigures(
            String businessCode, BigDecimal income, BigDecimal expense, BigDecimal netProfit) {
    }
}
