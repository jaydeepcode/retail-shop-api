package com.mangle.retailshopapp.recharge.model.response;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import com.mangle.retailshopapp.recharge.domain.RechargeStatus;
import com.mangle.retailshopapp.recharge.domain.ServiceType;

/**
 * One row of the worklist (design-api.md §3.2 endpoints #8 and #11).
 *
 * <p>⚠ THE WORKLIST IS A LEFTOVER TRAY, NOT A QUEUE (log §14.10). Measured: 468
 * of 681 active hours held exactly one recharge, the busiest hour in six months
 * held 7, and 89% of recharges have more than five minutes before the next. It is
 * normally EMPTY, so the screen should read as "nothing waiting" rather than as a
 * list that happens to have no rows.
 *
 * <p>{@code status} and the three vendor fields were added when
 * {@code /recharges/failures} grew to also carry a stuck-{@code PENDING} row
 * past the 60-minute mark (design-vendor-gateway.md §5.1, §6.2) — the list is
 * no longer homogeneously {@code FAILED}, so a client needs {@code status} to
 * tell the two kinds of row apart. {@code failureReason} stays {@code null}
 * on a stuck-{@code PENDING} row exactly as it always has for any non-failed
 * one.
 */
public record RechargeWorkItemResponse(
        int rechargeId,
        String reference,
        ServiceType serviceType,
        String number,
        String operatorCode,
        String operatorName,
        String routeCode,
        BigDecimal amount,
        BigDecimal surcharge,
        LocalDateTime rechargeAt,
        int paymentId,
        String failureReason,
        RechargeStatus status,
        String vendorStatus,
        String vendorMessage,
        LocalDateTime statusCheckedAt) {
}
