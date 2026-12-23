package com.mangle.retailshopapp.recharge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/**
 * One row per vendor integration (V44, design-vendor-gateway.md §3.1).
 *
 * <p>{@code VENDOR_CODE} is also the Spring bean name of the
 * {@code RechargeGateway} implementation that serves it — the adapter is
 * resolved from a bean-name-keyed map, never an {@code if} chain (§3.1).
 *
 * <p>{@code BASE_URL} is documentation only — A1Topup's published base, for an
 * admin screen or a support conversation. It is NOT what the real adapter
 * calls: that reads its endpoint from Spring config
 * ({@code a1topup.api.base-url}), profile-specific, the same way
 * {@code water.esp.api.url} already differs across
 * local/container/rehearsal/prod. Switching sandbox to live is a config
 * change in both places that matter, never a code change.
 */
@Getter
@Setter
@Entity
@Table(name = "rc_vendor")
public class RcVendor {

    @Id
    @Column(name = "VENDOR_CODE", nullable = false, length = 20)
    private String vendorCode;

    @Column(name = "ROUTE_CODE", nullable = false, length = 20)
    private String routeCode;

    @Column(name = "DISPLAY_NAME", nullable = false, length = 45)
    private String displayName;

    @Column(name = "BASE_URL", nullable = false, length = 255)
    private String baseUrl;

    @Column(name = "AUTH_TYPE", nullable = false, length = 20)
    private String authType;

    /** A property-name reference, e.g. {@code a1topup.api.token} — never the raw secret. */
    @Column(name = "CREDENTIAL_REF", nullable = false, length = 100)
    private String credentialRef;

    @Column(name = "SUPPORTS_WEBHOOK", nullable = false)
    private boolean supportsWebhook;

    @Column(name = "SUPPORTS_POLL", nullable = false)
    private boolean supportsPoll;

    @Column(name = "IS_ACTIVE", nullable = false)
    private boolean active;

    @Column(name = "NOTE", length = 255)
    private String note;
}
