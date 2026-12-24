package com.mangle.retailshopapp.recharge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/**
 * This shop's own operator code, mapped onto one vendor's own, unrelated,
 * short code (V44, design-vendor-gateway.md §3.1, §3.2).
 *
 * <p>A table, never a {@code switch} — {@link RefRechargeRoute#floatAccountFor}
 * is the one hardcoded switch this design deliberately leaves alone (§3.3),
 * because a vendor-code mapping is a pure data fact a non-engineer could
 * eventually edit, the same way {@code rc_operator.DEFAULT_ROUTE_CODE}
 * already is.
 *
 * <p>⚠ EMPTY AS OF V44 — see that migration's own comment. The adapter
 * ({@code A1TopupGateway}) treats a missing row here as a {@code CONFIG}-
 * category {@code VENDOR_ERROR}, never a hard failure: an unmapped operator
 * is a configuration gap to fix, not a recharge that genuinely failed.
 */
@Getter
@Setter
@Entity
@Table(name = "rc_vendor_operator_map")
public class RcVendorOperatorMap {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "ID")
    private Integer id;

    @Column(name = "VENDOR_CODE", nullable = false, length = 20)
    private String vendorCode;

    @Column(name = "OPERATOR_CODE", nullable = false, length = 20)
    private String operatorCode;

    @Column(name = "VENDOR_OPERATOR_CODE", nullable = false, length = 20)
    private String vendorOperatorCode;

    @Column(name = "VENDOR_CIRCLE_CODE", length = 20)
    private String vendorCircleCode;
}
