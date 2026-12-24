package com.mangle.retailshopapp.recharge.model.response;

import java.time.LocalDateTime;

import com.mangle.retailshopapp.recharge.model.RcVendorCallLog;

/**
 * One {@code rc_vendor_call_log} row — the support/reference drill-down
 * (design-vendor-gateway.md §4.1, §11's {@code GET .../vendor-log}). Every
 * submit/poll/balance-probe attempt, raw and untouched, oldest first.
 *
 * <p>Not used by the live counter screen at all — {@code RechargeResponse}'s
 * own denormalized {@code vendorStatus}/{@code vendorMessage} fields are the
 * cheap read for that. This is "show me everything that happened," read far
 * less often, by staff chasing a support conversation or a disputed top-up.
 */
public record VendorCallLogResponse(
        long id,
        String vendorCode,
        String callType,
        LocalDateTime requestedAt,
        String outcome,
        String errorCategory,
        String rawResponse,
        Integer httpStatus,
        String vendorTxid) {

    public static VendorCallLogResponse from(RcVendorCallLog log) {
        return new VendorCallLogResponse(
                log.getId(),
                log.getVendorCode(),
                log.getCallType(),
                log.getRequestedAt(),
                log.getOutcome(),
                log.getErrorCategory(),
                log.getRawResponse(),
                log.getHttpStatus(),
                log.getVendorTxid());
    }
}
