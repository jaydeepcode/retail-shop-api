package com.mangle.retailshopapp.recharge.model.response;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * What a rate correction posted (next-session-rates-screen.md, "the posted
 * correction's amount and direction... not a guess computed client-side").
 *
 * <p>{@code debitAccountCode}/{@code creditAccountCode} name the two legs
 * directly rather than an enum the client would have to decode — one of them
 * is always {@code INC_RCHG_COMM} and the other the float account the rate's
 * operator and route resolve to.
 */
public record RateCorrectionResponse(
        long voucherId,
        String debitAccountCode,
        String creditAccountCode,
        BigDecimal amount,
        LocalDate asOfDate) {
}
