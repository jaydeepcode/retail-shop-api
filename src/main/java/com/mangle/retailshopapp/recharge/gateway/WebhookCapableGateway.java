package com.mangle.retailshopapp.recharge.gateway;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Not implemented in v1 — webhook is deferred, poll is the only resolution
 * path for now (design-vendor-gateway.md §3, §5, decided 2026-12-21: no public
 * inbound domain exists yet).
 *
 * <p>Kept as a separate, optional interface rather than folded into
 * {@link RechargeGateway} so that {@code A1TopupGateway} (step 4) simply never
 * implements it, with nothing to stub out or leave unused. If the deployment
 * target ever gets a public inbound domain, a vendor implements this
 * alongside {@code RechargeGateway} — this document and this interface do not
 * need to change to add that.
 */
public interface WebhookCapableGateway {

    /** Signature/shape check, vendor-specific. */
    boolean verifyCallback(HttpServletRequest raw);

    GatewayResult parseCallback(HttpServletRequest raw);
}
