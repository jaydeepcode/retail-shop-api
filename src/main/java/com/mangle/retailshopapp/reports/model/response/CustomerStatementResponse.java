package com.mangle.retailshopapp.reports.model.response;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * One customer's position across every business — {@code AR_WATER},
 * {@code AR_RECHARGE}, {@code AR_TICKET} and the {@code ADV_*} accounts
 * together (endpoint 16, design-ledger-api.md §1.4, FRD §8.7).
 *
 * <p>⚠ ONE SIGNED {@code netPosition}, NOT AN OWED/ADVANCE PAIR. §1.4 says this
 * endpoint shows "the single net position … rather than two numbers" — unlike
 * {@code CreditStatementResponse}'s {@code outstanding}/{@code advanceHeld},
 * which is the two-number shape this endpoint deliberately does not repeat.
 * Positive means the customer owes the shop; negative means the shop holds an
 * advance.
 */
public record CustomerStatementResponse(
        int customerId,
        String customerName,
        BigDecimal netPosition,
        List<StatementLine> lines) {

    public record StatementLine(
            long voucherId,
            LocalDate voucherDate,
            String accountCode,
            BigDecimal drAmount,
            BigDecimal crAmount,
            String lineNarration) {

        public static StatementLine from(Object[] row) {
            return new StatementLine(
                    ((Number) row[0]).longValue(),
                    ((java.sql.Date) row[1]).toLocalDate(),
                    (String) row[2],
                    ((BigDecimal) row[3]).setScale(2),
                    ((BigDecimal) row[4]).setScale(2),
                    (String) row[5]);
        }
    }
}
