package com.mangle.retailshopapp.recharge.gateway;

/**
 * One shape for both a submit reply and a status-poll reply
 * (design-vendor-gateway.md §3 — "{@code GatewaySubmitResult}/
 * {@code GatewayStatusResult} collapse every vendor's vocabulary down to one
 * enum"). The design doc names two types; this codebase uses one record for
 * both, since nothing distinguishes their fields — a submit reply and a status
 * reply carry exactly the same information, so a second type would be a
 * rename, not a different shape.
 *
 * @param outcome        never {@code null}
 * @param vendorTxId     the vendor's own transaction id, once it has assigned
 *                       one; {@code null} on a hard rejection or a
 *                       {@code VENDOR_ERROR} that never reached the vendor
 * @param vendorStatus   the raw vendor status string, for display
 *                       ({@code rc_recharge.VENDOR_STATUS})
 * @param vendorMessage  a human-readable message: the failure reason on
 *                       {@code FAILURE}, or the integration-trouble note on
 *                       {@code VENDOR_ERROR}
 * @param errorCategory  nullable, only meaningful on {@code VENDOR_ERROR}:
 *                       {@code AUTH}/{@code IP_WHITELIST}/{@code NETWORK}/
 *                       {@code VENDOR_DOWN}/{@code CONFIG}/{@code UNKNOWN}
 *                       (§4.1) — {@code rc_vendor_call_log.ERROR_CATEGORY}'s
 *                       own vocabulary, enforced there by a {@code CHECK}
 */
public record GatewayResult(
        GatewayOutcome outcome,
        String vendorTxId,
        String vendorStatus,
        String vendorMessage,
        String errorCategory) {

    public static GatewayResult success(String vendorTxId, String vendorStatus) {
        return new GatewayResult(GatewayOutcome.SUCCESS, vendorTxId, vendorStatus, null, null);
    }

    public static GatewayResult pending(String vendorTxId, String vendorStatus) {
        return new GatewayResult(GatewayOutcome.PENDING, vendorTxId, vendorStatus, null, null);
    }

    public static GatewayResult failure(String vendorTxId, String vendorStatus, String vendorMessage) {
        return new GatewayResult(GatewayOutcome.FAILURE, vendorTxId, vendorStatus, vendorMessage, null);
    }

    public static GatewayResult vendorError(String vendorMessage, String errorCategory) {
        return new GatewayResult(GatewayOutcome.VENDOR_ERROR, null, null, vendorMessage, errorCategory);
    }
}
