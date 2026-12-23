package com.mangle.retailshopapp.recharge.gateway;

import java.math.BigDecimal;

/**
 * One contract per vendor, selected at runtime by the recharge's resolved
 * route (design-vendor-gateway.md §3). Implementations are Spring beans named
 * after {@code rc_vendor.VENDOR_CODE} (e.g. {@code @Component("A1TOPUP_API")}),
 * resolved from a {@code Map<String, RechargeGateway>} injected by Spring
 * Data's bean-name-keyed map support — onboarding a second vendor is one new
 * bean plus config rows, never a change to the code that calls this interface.
 *
 * <p>⚠ <b>NO METHOD HERE THROWS A BUSINESS EXCEPTION.</b> A vendor's specific
 * error vocabulary must never leak past its adapter (§2 goal 5) — a timeout, a
 * DNS failure, a 5xx, or any other unreachable-vendor condition is the
 * adapter's own job to catch and translate into
 * {@link GatewayResult#vendorError}, never to let escape as an exception the
 * caller has to guess the meaning of. This also keeps the call site exactly
 * where the no-I/O-inside-a-transaction rule needs it: the caller never needs
 * a try/catch around a network call to decide whether to roll back.
 */
public interface RechargeGateway {

    GatewayResult submit(GatewaySubmitRequest request);

    GatewayResult checkStatus(String vendorOrderId);

    /** Best-effort; not all vendors offer one. */
    BigDecimal balance();
}
