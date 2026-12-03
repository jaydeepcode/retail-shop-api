package com.mangle.retailshopapp.accounting.model;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/**
 * The append-only signed-delta log behind a float's valuation (V24,
 * design-ledger.md §3.2).
 *
 * <p>⚠ <b>SIGNED DELTAS ARE THE WHOLE DESIGN.</b> Because every event appends a
 * row and both money columns are signed, one expression is automatically the
 * running weighted average after any number of top-ups at any number of prices:
 * {@code SUM(COST_DELTA) / NULLIF(SUM(FACE_DELTA), 0)}. There is no running field
 * to keep in step, which is why §3.4 can say the weighted average is derived and
 * never stored.
 *
 * <p>⚠ <b>APPEND-ONLY IS ENFORCED BY A TRIGGER, NOT BY CONVENTION</b>
 * ({@code trg_acc_float_movement_bu}): every {@code UPDATE} raises
 * {@code SQLSTATE 45000}. The running average is a {@code SUM} over these rows,
 * so a mutable row would silently restate the cost basis of every sale after it.
 * Nothing here ever updates one.
 *
 * <p>⚠ <b>{@code SALE} and {@code REVERSAL} rows, as of V37 (log §18/§19).</b>
 * Endpoint 19 appends a {@code TOPUP} row per top-up; {@code RechargeLedgerPostings}
 * now appends a {@code SALE} row per completion and a {@code REVERSAL} row when
 * one is reversed, mirroring the original rather than recomputing it — same
 * principle as the GL legs it mirrors. Before this, sales never appended
 * anything, so {@code SUM(FACE_DELTA)} was the total ever topped up rather than
 * the portal's actual balance, and {@code SUM(COST_DELTA)} silently diverged
 * from the GL after the first sale on any float — invisible while every wallet
 * sat at a 1.0 ratio, where the GL math happened to still come out right on its
 * own. Found by running a real bonus-topup sale end to end, not by inspection.
 */
@Getter
@Setter
@Entity
@Table(name = "acc_float_movement")
public class AccFloatMovement {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "MOVEMENT_ID")
    private Long movementId;

    @Column(name = "ACCOUNT_CODE", nullable = false, length = 30)
    private String accountCode;

    /** {@code ref_float_movement_type}: TOPUP | SALE | REVERSAL | ADJUST. */
    @Column(name = "MOVEMENT_TYPE", nullable = false, length = 12)
    private String movementType;

    /** Signed: {@code +10000.00} on a top-up, {@code -199.00} on a sale. */
    @Column(name = "FACE_DELTA", nullable = false, precision = 38, scale = 2)
    private BigDecimal faceDelta;

    @Column(name = "COST_DELTA", nullable = false, precision = 38, scale = 2)
    private BigDecimal costDelta;

    /**
     * Set on {@code TOPUP} only, and {@code ck_fmov_topup} enforces exactly that.
     * Null on weighted-average consumption, because a sale does not draw from an
     * identifiable batch.
     */
    @Column(name = "BATCH_ID")
    private Long batchId;

    @Column(name = "VOUCHER_ID", nullable = false)
    private Long voucherId;

    @Column(name = "RECHARGE_ID")
    private Integer rechargeId;

    /**
     * The ratio that WAS used, not redundancy: it lets a historical recharge's
     * cost be explained after the weighted average has moved on (§3.2, L8). Null
     * on a top-up, which sets the ratio rather than applying one.
     */
    @Column(name = "APPLIED_WA", precision = 18, scale = 8)
    private BigDecimal appliedWa;

    @Column(name = "APPLIED_RATE_ID")
    private Long appliedRateId;

    @Column(name = "MOVED_AT", nullable = false)
    private LocalDateTime movedAt;

    @Column(name = "NOTE", length = 255)
    private String note;

    @Column(name = "CRE_DTTM", insertable = false, updatable = false)
    private LocalDateTime creDttm;
}
