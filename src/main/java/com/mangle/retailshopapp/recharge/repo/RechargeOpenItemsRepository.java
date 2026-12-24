package com.mangle.retailshopapp.recharge.repo;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import com.mangle.retailshopapp.recharge.domain.RechargeStatus;
import com.mangle.retailshopapp.recharge.model.RcRecharge;

/**
 * Open items — the worklist and unresolved failures.
 *
 * <p>⚠ NO METHOD HERE MAY TAKE A FINANCIAL-YEAR SCOPE. That is requirement 9's
 * structural enforcement (design-domain.md §7.1(d)): the financial year is a
 * view filter and must never scope open items. A year filter cannot leak in
 * without someone editing this interface and noticing this comment.
 *
 * <p>{@link #findUnresolvedFailures}'s {@code pendingStuckCutoff} is NOT that
 * — it is an elapsed-time operational threshold ("has this been PENDING over
 * 60 minutes"), not a calendar filter, and it widens what counts as open
 * rather than narrowing it. The distinction this class actually enforces is
 * "never fewer open items because of when it happened," which this
 * parameter does not violate.
 *
 * <p>Extends Spring Data's bare {@code Repository} rather than
 * {@code JpaRepository} for the same reason — inheriting {@code findAll(Example)}
 * and the rest would hand callers date-capable query methods through the back
 * door.
 *
 * <p>Ordered OLDEST FIRST, because these are chores rather than news (§7.1(d)).
 * And worth knowing before building a queue UI: §14.10 measured 468 of 681 active
 * hours holding exactly one recharge, the busiest hour in six months holding 7,
 * and 89% of recharges having more than five minutes before the next. The
 * worklist is a leftover tray and is normally EMPTY.
 */
public interface RechargeOpenItemsRepository extends Repository<RcRecharge, Integer> {

    /**
     * The worklist: everything awaiting a recharge, optionally narrowed to one
     * operator or route.
     *
     * <p>Null means "any" for both filters, which keeps one query where four
     * derived-name methods would otherwise appear.
     */
    @Query("""
            select r from RcRecharge r
             where r.statusCode = com.mangle.retailshopapp.recharge.domain.RechargeStatus.AWAITING_RECHARGE
               and (:operatorCode is null or r.operatorCode = :operatorCode)
               and (:routeCode    is null or r.routeCode    = :routeCode)
             order by r.rechargeDttm asc
            """)
    Page<RcRecharge> findAwaiting(@Param("operatorCode") String operatorCode,
                                  @Param("routeCode") String routeCode,
                                  Pageable pageable);

    /**
     * Unresolved failures, plus any {@code PENDING} row stuck past the
     * 60-minute mark.
     *
     * <p>⚠ ONE STATUS, NOT A PAIR, for the {@code FAILED} half. design-api.md
     * §3.2 endpoint #11 describes this as "{@code status=FAILED,
     * resolution=NONE}", but on this schema a resolved failure has MOVED to
     * {@code RETRIED} or {@code REFUNDED} — §5.2: "no extra
     * {@code IS_RESOLVED} flag". So {@code STATUS_CODE = 'FAILED'} is exactly
     * the unresolved set, and adding a second predicate there would be a
     * no-op that implied a column exists.
     *
     * <p>The {@code PENDING} half was added for design-vendor-gateway.md
     * §5.1/§6.2: "the same visibility {@code GET .../failures} already gives
     * an unresolved {@code FAILED} row, extended to a {@code PENDING} row
     * this old, so a stuck recharge doesn't just silently stop being checked
     * with nobody noticing." {@code pendingStuckCutoff} is a parameter rather
     * than {@code CURRENT_TIMESTAMP} in the query so the caller's
     * {@code Clock} stays the one source of "now" (as {@code ClockConfig}'s
     * own javadoc requires) and so a test can assert the exact 60-minute
     * boundary without a real clock. ⚠ Still not a date FILTER in the sense
     * this class's own javadoc forbids — it is an elapsed-time threshold on
     * an open item, not a financial-year scope.
     */
    @Query("""
            select r from RcRecharge r
             where r.statusCode = com.mangle.retailshopapp.recharge.domain.RechargeStatus.FAILED
                or (r.statusCode = com.mangle.retailshopapp.recharge.domain.RechargeStatus.PENDING
                    and r.statusChangedAt < :pendingStuckCutoff)
             order by r.rechargeDttm asc
            """)
    Page<RcRecharge> findUnresolvedFailures(@Param("pendingStuckCutoff") LocalDateTime pendingStuckCutoff,
                                            Pageable pageable);

    /**
     * Everything not in a terminal status, for the end-of-day open exposure
     * COUNT.
     *
     * <p>The AMOUNT held is read from the ledger rather than assembled here: under
     * log §7.2 collected cash sits in {@code RCHG_PENDING} until completion, so
     * open exposure is one account balance. §7.1(c) records that the warning text
     * stays the same and only its source changes — "the figure becomes
     * reconcilable instead of merely displayed".
     */
    @Query("""
            select r.statusCode, count(r), coalesce(sum(r.amount), 0)
              from RcRecharge r
             where r.statusCode in :openStatuses
             group by r.statusCode
            """)
    List<Object[]> countOpenByStatus(@Param("openStatuses") List<RechargeStatus> openStatuses);
}
