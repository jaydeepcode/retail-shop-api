package com.mangle.retailshopapp.recharge.model;

import java.time.LocalDateTime;

import com.mangle.retailshopapp.recharge.gateway.GatewayResult;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/**
 * Every submit/poll/balance-probe attempt, raw and untouched (V44,
 * design-vendor-gateway.md §4.1). The support/reference drill-down — the
 * history list reads {@code rc_recharge}'s own denormalized
 * {@code VENDOR_STATUS}/{@code VENDOR_MESSAGE} instead, never this table.
 *
 * <p>{@code Long}, not {@code Integer}: V44 declares {@code ID BIGINT}, the
 * same reasoning {@code acc_voucher.VOUCHER_ID} already follows — this grows
 * with every poll tick against a {@code PENDING} row, not once per recharge.
 */
@Getter
@Setter
@Entity
@Table(name = "rc_vendor_call_log")
public class RcVendorCallLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "ID")
    private Long id;

    @Column(name = "RECHARGE_ID", nullable = false)
    private Integer rechargeId;

    @Column(name = "VENDOR_CODE", nullable = false, length = 20)
    private String vendorCode;

    /** {@code SUBMIT | STATUS_POLL | BALANCE_PROBE} — checked in the schema. */
    @Column(name = "CALL_TYPE", nullable = false, length = 20)
    private String callType;

    @Column(name = "REQUESTED_AT", nullable = false)
    private LocalDateTime requestedAt;

    /** {@code SUCCESS | PENDING | FAILURE | VENDOR_ERROR} — checked in the schema. */
    @Column(name = "OUTCOME", nullable = false, length = 20)
    private String outcome;

    @Column(name = "ERROR_CATEGORY", length = 20)
    private String errorCategory;

    @Column(name = "RAW_RESPONSE")
    private String rawResponse;

    @Column(name = "HTTP_STATUS")
    private Integer httpStatus;

    @Column(name = "VENDOR_TXID", length = 64)
    private String vendorTxid;

    public static RcVendorCallLog of(Integer rechargeId, String vendorCode, String callType,
                                     LocalDateTime requestedAt, GatewayResult result) {
        RcVendorCallLog log = new RcVendorCallLog();
        log.rechargeId = rechargeId;
        log.vendorCode = vendorCode;
        log.callType = callType;
        log.requestedAt = requestedAt;
        log.outcome = result.outcome().name();
        log.errorCategory = result.errorCategory();
        log.rawResponse = result.vendorStatus() == null && result.vendorMessage() == null
                ? null
                : "status=" + result.vendorStatus() + "; message=" + result.vendorMessage();
        log.vendorTxid = result.vendorTxId();
        return log;
    }
}
