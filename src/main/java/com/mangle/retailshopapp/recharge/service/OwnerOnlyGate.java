package com.mangle.retailshopapp.recharge.service;

import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import com.mangle.retailshopapp.apierror.OwnerApprovalRequiredException;
import com.mangle.retailshopapp.config.SecurityConstants;

/**
 * "Only the owner's own login can supersede or correct a rate"
 * (next-session-rates-screen.md, "Owner-only gating").
 *
 * <p>Deliberately not in {@code SecurityConfig}'s URL matcher or a
 * {@code @PreAuthorize}: both route the denial through Spring Security's
 * {@code AccessDeniedException} path, which the module's own error model does
 * not speak and which {@code AuthInterceptor.ts} on the client reads as "token
 * probably expired" and retries once, for a problem a fresh token cannot fix.
 * {@code SecurityConfig.java:131-139} is also explicit that {@code /recharge/**}
 * admitting both authorities, and no {@code @PreAuthorize} anywhere in the
 * module, are deliberate. So this is a plain {@code if} inside the service,
 * the same shape {@code StaffIdentityResolver} uses to read the acting user
 * from {@code Authentication} rather than from the request body.
 *
 * <p>One place rather than two: {@code CommissionRateAdminService}'s
 * close-and-supersede write and {@code RechargeLedgerPostings}' correction
 * posting both need the identical check as the first thing they do.
 */
@Component
public class OwnerOnlyGate {

    /**
     * @param action named in the refusal sentence, e.g. "supersede a commission
     *               rate" or "post a rate correction" — what the caller was
     *               trying to do, not who they are
     * @throws OwnerApprovalRequiredException 422 — anything but the owner's own
     *         login, including no authentication at all
     */
    public void requireOwner(Authentication authentication, String action) {
        boolean isOwner = authentication != null && authentication.getAuthorities().stream()
                .anyMatch(a -> SecurityConstants.ADMIN_USER.equals(a.getAuthority()));
        if (!isOwner) {
            throw new OwnerApprovalRequiredException(action);
        }
    }
}
