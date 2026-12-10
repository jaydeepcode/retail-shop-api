package com.mangle.retailshopapp.accounting.repo;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.mangle.retailshopapp.accounting.model.AccFloatMovement;

/**
 * The append-only float movement log (V24, design-ledger.md §3.2).
 *
 * <p>⚠ INSERT AND READ ONLY, AND NEVER AN UPDATE.
 * {@code trg_acc_float_movement_bu} raises {@code SQLSTATE 45000} on every
 * {@code UPDATE}, because the running weighted average is a {@code SUM} over
 * these rows and a mutable row would restate the cost basis of every sale after
 * it. {@code JpaRepository.save} on a row with an id IS an update, so nothing
 * here may re-save one.
 *
 * <p>The face-side total is read through
 * {@code AccBalanceRepository.faceLedgerOf}, which is a native
 * {@code SUM(FACE_DELTA)} — kept there because that is where the close reads it.
 */
@Repository
public interface AccFloatMovementRepository extends JpaRepository<AccFloatMovement, Long> {

    /**
     * The running weighted-average cost per unit of face (design-ledger.md §3.4):
     * {@code SUM(COST_DELTA) / SUM(FACE_DELTA)} over every movement an account has
     * ever had. {@code NULL} only if the account has no movements at all, which
     * cannot happen for a wallet a recharge is being sold against — the opening
     * balance migration gives every reconcilable float an {@code ADJUST} row
     * before the counter ever sells from it.
     *
     * <p>⚠ No {@code FOR UPDATE}, unlike design-ledger.md §3.4's own query —
     * matching this codebase's current practice elsewhere in the ledger, which
     * has no row-locking on {@code acc_account} either (§3.5's lock is prose, not
     * code, as of this writing). Measured peak is ~40 recharges/day; add the lock
     * if that ever changes.
     */
    @Query(value = "SELECT SUM(COST_DELTA) / NULLIF(SUM(FACE_DELTA), 0) "
            + "FROM acc_float_movement WHERE ACCOUNT_CODE = :code", nativeQuery = true)
    BigDecimal weightedAverageCostOf(@Param("code") String code);

    /**
     * The {@code SALE} row a completion wrote for this recharge, so a reversal
     * can mirror it rather than recompute it — same reasoning as
     * {@code RechargeLedgerPostings.reverseCompletion} mirroring the GL legs:
     * recomputing would use today's {@code WA}, not the one actually applied.
     *
     * <p>Empty for a recharge completed before this row was written (a
     * pre-existing gap this repository method's caller closes) — there is
     * nothing to mirror, and that is not an error.
     */
    Optional<AccFloatMovement> findByRechargeIdAndMovementType(Integer rechargeId, String movementType);

    /**
     * Every {@code SALE} row a now-closed rate produced, joined to its recharge
     * for the amount that was collected (next-session-rates-screen.md, backend
     * scope 3). {@code APPLIED_RATE_ID} is this join's whole mechanism — and it
     * is only ever set for a {@code TXN_RATE} wallet's completion
     * ({@code RechargeLedgerPostings.computeConsumption}); a {@code BONUS_TOPUP}
     * wallet's {@code SALE} rows always carry a {@code NULL} here, so this
     * returns empty for one and the caller must not read that as "nothing to
     * correct" without checking the wallet's {@code FLOAT_PATTERN} first.
     *
     * <p>A native join rather than JPQL, matching {@link #weightedAverageCostOf}:
     * {@code AccFloatMovement.rechargeId} is a plain column, not a mapped
     * relationship, and the aggregation this feeds needs the raw rows anyway —
     * recomputing each one through {@code FloatConsumption} is what keeps the
     * correction's rounding identical to the posting it corrects, rather than a
     * second formula that could drift from it.
     */
    @Query(value = "SELECT r.AMOUNT AS amount, m.APPLIED_WA AS appliedWa, "
            + "m.ACCOUNT_CODE AS accountCode "
            + "FROM acc_float_movement m JOIN rc_recharge r ON r.RECHARGE_ID = m.RECHARGE_ID "
            + "WHERE m.APPLIED_RATE_ID = :rateId AND m.MOVEMENT_TYPE = 'SALE'",
            nativeQuery = true)
    List<SaleUnderRate> findSalesUnderRate(@Param("rateId") Long rateId);

    /** Projection for {@link #findSalesUnderRate}. */
    interface SaleUnderRate {
        BigDecimal getAmount();

        BigDecimal getAppliedWa();

        String getAccountCode();
    }
}
