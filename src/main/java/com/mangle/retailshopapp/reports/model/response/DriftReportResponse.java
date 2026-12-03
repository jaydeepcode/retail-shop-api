package com.mangle.retailshopapp.reports.model.response;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * The six drift/imbalance checks of design-ledger.md §6.4, as one response
 * (endpoint 17, design-ledger-api.md §1.4).
 *
 * <p>Every list is empty on a clean ledger; a nonempty one names the rows that
 * drifted rather than just a count, because "3 accounts drifted" is not
 * actionable and the row is.
 *
 * <p>{@code openingDate} is D, or {@code null} if the ledger has not been
 * opened — in which case {@link #recharge} and {@link #missingVouchers} are
 * always empty, not because nothing has drifted but because neither query has
 * a go-live date to filter from (design-ledger.md §6.4, queries 4 and 5). The
 * field says why, rather than leaving a silent empty list to be misread as
 * "clean".
 */
public record DriftReportResponse(
        LocalDate openingDate,
        List<UnbalancedVoucher> unbalancedOrUnsealedVouchers,
        BigDecimal ledgerNetBalance,
        List<WaterBalanceDrift> water,
        List<RechargeAmountDrift> recharge,
        List<MissingVoucher> missingVouchers,
        List<FloatDrift> floats) {

    /** Query 1: a voucher whose legs do not sum, or that was never sealed. */
    public record UnbalancedVoucher(long voucherId, BigDecimal dr, BigDecimal cr) {
        public static UnbalancedVoucher from(Object[] row) {
            return new UnbalancedVoucher(
                    ((Number) row[0]).longValue(),
                    ((BigDecimal) row[1]).setScale(2),
                    ((BigDecimal) row[2]).setScale(2));
        }
    }

    /** Query 3: a water customer whose cached tally disagrees with AR_WATER. */
    public record WaterBalanceDrift(int custId, BigDecimal cachedBalance, BigDecimal ledgerBalance) {
        public static WaterBalanceDrift from(Object[] row) {
            return new WaterBalanceDrift(
                    ((Number) row[0]).intValue(),
                    ((BigDecimal) row[1]).setScale(2),
                    ((BigDecimal) row[2]).setScale(2));
        }
    }

    /** Query 4: a recharge sale whose voucher disagrees with its cached total. */
    public record RechargeAmountDrift(int txnId, BigDecimal txnTotalAmt, BigDecimal voucherDr) {
        public static RechargeAmountDrift from(Object[] row) {
            return new RechargeAmountDrift(
                    ((Number) row[0]).intValue(),
                    ((BigDecimal) row[1]).setScale(2),
                    ((BigDecimal) row[2]).setScale(2));
        }
    }

    /** Query 5: an operational sale with no voucher at all — the silent-miss detector. */
    public record MissingVoucher(int txnId, LocalDateTime txnDttm, BigDecimal txnTotalAmt) {
        public static MissingVoucher from(Object[] row) {
            return new MissingVoucher(
                    ((Number) row[0]).intValue(),
                    ((java.sql.Timestamp) row[1]).toLocalDateTime(),
                    ((BigDecimal) row[2]).setScale(2));
        }
    }

    /** Query 6: a float's face table disagrees with its GL cost balance. */
    public record FloatDrift(String accountCode, BigDecimal glCost, BigDecimal costSum) {
        public static FloatDrift from(Object[] row) {
            return new FloatDrift(
                    (String) row[0],
                    ((BigDecimal) row[1]).setScale(2),
                    ((BigDecimal) row[2]).setScale(2));
        }
    }
}
