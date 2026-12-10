package com.mangle.retailshopapp.recharge.model.response;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * One row of {@code acc_commission_rate}, open or closed
 * (next-session-rates-screen.md, backend scope 4's {@code GET /recharge/rates}).
 *
 * <p>{@code ratePct} is carried exactly as stored — a percentage, not a
 * fraction ({@code AccCommissionRate.java:23-27}): {@code 2.900000} means 2.9%,
 * and this response must never divide or multiply it.
 *
 * <p>{@code correctable} mirrors {@code RechargeLedgerPostings.postRateCorrection}'s
 * own {@code BONUS_TOPUP} refusal (next-session-rates-screen.md follow-up): false
 * for {@code ARTL}/{@code RJIO}/{@code VI}'s {@code DIRECT} rows, whose margin is
 * captured and re-checked at top-up time on every future top-up — superseding is
 * already the complete fix for those three, so the screen should not offer
 * "Correct" on them at all. It is a property of the operator+route's wallet, not
 * of this particular row, so it does not depend on whether the row is open or
 * closed.
 *
 * <p>{@code correctionVoucherId}/{@code correctionAmount}/{@code correctionAsOfDate}
 * are null until a correction has actually been posted against this (closed) row —
 * read back from the voucher {@code postRateCorrection} wrote, rather than
 * learned by calling it again and reading its idempotent replay, which looks like
 * a write from the outside.
 */
public record RateResponse(
        long rateId,
        String operatorCode,
        String routeCode,
        String planTier,
        BigDecimal minAmount,
        BigDecimal maxAmount,
        BigDecimal ratePct,
        LocalDate effectiveFrom,
        LocalDate effectiveTo,
        String note,
        Long supersededBy,
        boolean correctable,
        Long correctionVoucherId,
        BigDecimal correctionAmount,
        LocalDate correctionAsOfDate) {
}
