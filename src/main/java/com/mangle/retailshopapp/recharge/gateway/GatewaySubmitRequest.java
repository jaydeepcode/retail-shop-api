package com.mangle.retailshopapp.recharge.gateway;

import java.math.BigDecimal;

/**
 * What the recharge service tells a vendor adapter — vendor-agnostic fields
 * only (design-vendor-gateway.md §3). Translating this into whatever shape a
 * specific vendor wants (A1Topup: {@code operatorcode}/{@code number}/
 * {@code amount}/{@code orderid}/{@code circlecode} as query params) is the
 * adapter's job, and only the adapter's.
 *
 * @param operatorCode this shop's own operator code (e.g. {@code BSNL}), never
 *                      the vendor's — the adapter looks up
 *                      {@code rc_vendor_operator_map} itself
 * @param targetNumber  the mobile number or TV connection number, as typed
 * @param amount        the recharge face value, never including the surcharge
 * @param orderId       our own order reference — the recharge's own primary
 *                      key (or a short prefixed form of it), never a
 *                      vendor-generated value, so a poll or callback resolves
 *                      back to one row with no separate lookup table
 */
public record GatewaySubmitRequest(
        String operatorCode,
        String targetNumber,
        BigDecimal amount,
        String orderId) {
}
