package com.mangle.retailshopapp.recharge.model.request;

import java.math.BigDecimal;

import com.mangle.retailshopapp.settlement.SettlementMethod;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * A payment against a customer's tab (#16, next-session-s6.md step 10).
 *
 * <p>{@code method} takes {@code CASH} or {@code UPI} only — {@code CREDIT} is
 * refused at the service level, for the sentence it can give: a tab cannot be
 * paid down with more credit.
 *
 * <p>No {@code customerId} here: it is the path variable
 * ({@code POST /recharge/credit/customers/{customerId}/settlements}), unlike
 * {@link SettlementLineRequest}'s tender lines, which can each name a different
 * customer inside one basket.
 */
public record CreditSettlementRequest(

        @NotNull(message = "an amount is required")
        @DecimalMin(value = "0.01", message = "a settlement is at least 0.01")
        @Digits(integer = 8, fraction = 2, message = "an amount is held to the paisa")
        BigDecimal amount,

        @NotNull(message = "a payment method is required")
        SettlementMethod method,

        @Size(max = 64, message = "a reference is at most 64 characters")
        String reference,

        @Size(max = 255, message = "a note is at most 255 characters")
        String note) {
}
