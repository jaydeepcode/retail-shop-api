package com.mangle.retailshopapp.recharge.model.request;

import java.math.BigDecimal;
import java.time.LocalDate;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Close an open rate and insert its successor, as one unit
 * (next-session-rates-screen.md, backend scope 2 and 4).
 *
 * <p>There is no field for the identifying columns (operator, route, tier,
 * band): §4.1 makes them immutable, so the successor always carries the row
 * being closed's own values, never the request's. Changing any of them is a
 * different rate and needs a new row, not this endpoint.
 */
public record SupersedeRateRequest(

        /** A percentage, not a fraction: {@code 2.9} means 2.9%, matching {@code ck_rate_pct}. */
        @NotNull(message = "a new rate is required")
        @DecimalMin(value = "0.0", message = "a rate cannot be negative")
        @DecimalMax(value = "100.0", inclusive = false, message = "a rate must be under 100%")
        @Digits(integer = 3, fraction = 6, message = "a rate is held to six decimal places")
        BigDecimal newRatePct,

        @NotNull(message = "a close date is required")
        LocalDate closeDate,

        @Size(max = 255, message = "a note is at most 255 characters")
        String note) {
}
