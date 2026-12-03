package com.mangle.retailshopapp.reports.model.response;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * One row of an account's running transaction list (endpoint 15,
 * design-ledger-api.md §1.4).
 *
 * <p>{@code runningBalance} is signed in the account's own normal direction —
 * the same convention {@code acc_account_balance} (V26) and
 * {@code AccVoucherLineRepository.netPosition} use — rather than always
 * debit-positive, so a reader does not have to know the account's type to tell
 * whether it is growing or shrinking.
 */
public record LedgerLineResponse(
        long voucherId,
        LocalDate voucherDate,
        LocalDateTime voucherDttm,
        String narration,
        String sourceType,
        String sourceRef,
        long lineId,
        BigDecimal drAmount,
        BigDecimal crAmount,
        Integer partyCustId,
        String lineNarration,
        BigDecimal runningBalance) {

    public static LedgerLineResponse from(Object[] row) {
        return new LedgerLineResponse(
                ((Number) row[0]).longValue(),
                ((java.sql.Date) row[1]).toLocalDate(),
                ((java.sql.Timestamp) row[2]).toLocalDateTime(),
                (String) row[3],
                (String) row[4],
                (String) row[5],
                ((Number) row[6]).longValue(),
                ((BigDecimal) row[7]).setScale(2),
                ((BigDecimal) row[8]).setScale(2),
                row[9] == null ? null : ((Number) row[9]).intValue(),
                (String) row[10],
                ((BigDecimal) row[11]).setScale(2));
    }
}
