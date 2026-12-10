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
        Long supersededBy) {
}
