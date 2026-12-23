package com.mangle.retailshopapp.recharge.gateway;

/**
 * Every vendor's vocabulary, collapsed to one enum (design-vendor-gateway.md §3).
 *
 * <p>{@code SUCCESS}/{@code PENDING}/{@code FAILURE} map directly onto
 * A1Topup's three submit outcomes. {@code VENDOR_ERROR} is new relative to any
 * one vendor's own vocabulary — a connectivity/auth/config fault, not a
 * recharge outcome at all. ⚠ IT MUST NEVER BE TREATED AS {@code FAILURE}: a
 * {@code FAILURE} drives an auto-refund in the ledger and tells the customer
 * their recharge failed, while a {@code VENDOR_ERROR} means "we don't know
 * yet" and the recharge must stay exactly where it was
 * ({@code AWAITING_RECHARGE} or {@code PENDING}) — see
 * {@code RechargeFulfilmentService#recordVendorFault}.
 */
public enum GatewayOutcome {
    SUCCESS,
    PENDING,
    FAILURE,
    VENDOR_ERROR
}
