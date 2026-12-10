package com.mangle.retailshopapp.apierror;

/**
 * 422 — only the owner's own login may supersede or correct a commission rate
 * (next-session-rates-screen.md, "Owner-only gating").
 *
 * <p>Same shape as {@link NoCommissionRateException}: a 422 carrying a sentence
 * the counter can read aloud, not a 403. §3.5's model admits both the owner and
 * staff to {@code /recharge/**}, so this is service-layer policy, not a route
 * matcher — a staff member who tries one of these two writes is let past
 * {@code SecurityConfig} and refused here instead, with a code that does not
 * trip {@code AuthInterceptor.ts}'s "maybe my token expired" retry.
 */
public class OwnerApprovalRequiredException extends RechargeRuleViolationException {

    public OwnerApprovalRequiredException(String action) {
        super(ErrorCode.OWNER_APPROVAL_REQUIRED,
                "Only the owner's own login can " + action + ".");
    }
}
