package com.mangle.retailshopapp.accounting.repo;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import com.mangle.retailshopapp.accounting.model.AccAccount;

/**
 * Derived balances, read from the ledger's own view.
 *
 * <p>⚠ IT READS {@code acc_account_balance}, IT DOES NOT RECOMPUTE, for the
 * reason {@code recharge/repo/AccAccountBalanceRepository} spells out at length:
 * §2.6's published query put the seal filter in a {@code LEFT JOIN}'s {@code ON}
 * clause while every {@code SUM} reads the LINE table, so unsealed vouchers were
 * counted in every balance, and V26 is where that is fixed. A second hand-rolled
 * balance query would be a second chance to get it wrong, and the two would
 * disagree silently.
 *
 * <p><b>Why a second repository and not that one.</b> It lives in
 * {@code recharge/repo} and is scoped, by its own javadoc, to what the recharge
 * day summary needs — one account at a time, plus two per-date movement queries.
 * The close reads every pool member and every single reconcilable account in one
 * screen, and {@code accounting} importing from {@code recharge} would be a
 * module dependency pointing the wrong way, which is the objection that moved
 * the error vocabulary to {@code apierror} in the first place
 * (next-session-s5.md item 2).
 */
public interface AccBalanceRepository extends Repository<AccAccount, String> {

    /**
     * Each named account's signed balance in its normal direction, as the view
     * reports it.
     *
     * <p>⚠ ALL-TIME, NOT BOUNDED BY {@code reconDate}, and that is correct rather
     * than lazy. The counted figure is what is physically in the drawer at the
     * moment of counting, so the figure it is compared against has to be the
     * balance at that same moment — and because the sweep leaves every till at
     * zero (§1.1 step 5), the all-time balance IS the takings since the last
     * close. That is what {@code lastClosedAt} means by "the left edge of
     * {@code expectedAmount}".
     *
     * @return rows of {@code [ACCOUNT_CODE, BALANCE]}; an account with no
     *         postings still appears, at {@code 0.00}
     */
    @Query(value = "SELECT ACCOUNT_CODE, BALANCE FROM acc_account_balance "
            + "WHERE ACCOUNT_CODE IN (:codes)", nativeQuery = true)
    List<Object[]> balancesOf(@Param("codes") Collection<String> codes);

    /**
     * A float's face-side ledger figure: {@code SUM(FACE_DELTA)} over
     * {@code acc_float_movement} (§3, V24:98).
     *
     * <p>Kept apart from the cost-side balance above on purpose: comparing the
     * portal against this figure is the only independent check the design has on
     * float. ⚠ <b>NOT a 1.0 cost/face ratio for all four wallets</b> — that was
     * true when this javadoc was first written but V37/PR #27 overturned it for
     * {@code FLOAT_ARTL}/{@code FLOAT_VI}/{@code FLOAT_RJIO} (log §18/§19: they
     * are {@code BONUS_TOPUP}, not {@code TXN_RATE}), and nobody corrected the
     * sentence when that landed (found while building log §24/§25). The
     * comparison this figure enables stays a straight one regardless — it is
     * always face against face, never face against cost — which is why §2.5
     * keeps the ₹5 IMPS fee out of the cost basis and why this figure is recorded
     * rather than assumed equal to the cost-side balance.
     */
    @Query(value = "SELECT COALESCE(SUM(FACE_DELTA), 0) FROM acc_float_movement "
            + "WHERE ACCOUNT_CODE = :code", nativeQuery = true)
    BigDecimal faceLedgerOf(@Param("code") String code);

    /**
     * Every account's balance as of a date, grouped for the balance sheet
     * (endpoint 14, design-ledger-api.md §1.4).
     *
     * <p>⚠ NOT A READ OF {@code acc_account_balance} (V26), and that needs
     * saying because the rest of this class is built on never re-deriving what
     * that view already computes. The view is deliberately ALL-TIME (see
     * {@link #balancesOf}'s own javadoc) because every existing caller wants
     * "the takings since the last close". A balance SHEET wants a point in
     * time, which the view structurally cannot give — so this mirrors V26's
     * exact CASE expression (same seal-filter-inside-the-aggregate shape, same
     * NORMAL_BALANCE-driven sign) with one added predicate, rather than
     * building a second all-time balance query that could silently disagree
     * with the view's arithmetic.
     *
     * <p>No {@code IS_ACTIVE} filter, matching the view: a retired account
     * (SARAVATE) still has to appear if it carries a nonzero balance, or a
     * balance sheet that dropped a nonzero account would not balance.
     *
     * @return rows of {@code [ACCOUNT_CODE, DISPLAY_NAME, ACCOUNT_TYPE,
     *         BUSINESS_CODE, REPORT_GROUP, BALANCE]}, every account, zero where
     *         nothing sealed as of {@code asOf}
     */
    @Query(value = """
            SELECT a.ACCOUNT_CODE, a.DISPLAY_NAME, a.ACCOUNT_TYPE, a.BUSINESS_CODE, a.REPORT_GROUP,
                   CASE t.NORMAL_BALANCE
                        WHEN 'D' THEN COALESCE(SUM(CASE WHEN v.VOUCHER_ID IS NULL THEN 0
                                                        ELSE l.DR_AMOUNT - l.CR_AMOUNT END), 0)
                        ELSE          COALESCE(SUM(CASE WHEN v.VOUCHER_ID IS NULL THEN 0
                                                        ELSE l.CR_AMOUNT - l.DR_AMOUNT END), 0)
                   END AS BALANCE
            FROM       acc_account       a
            JOIN       ref_account_type  t ON t.CODE = a.ACCOUNT_TYPE
            LEFT JOIN  acc_voucher_line  l ON l.ACCOUNT_CODE = a.ACCOUNT_CODE
            LEFT JOIN  acc_voucher       v ON v.VOUCHER_ID = l.VOUCHER_ID
                                           AND v.SEALED_AT IS NOT NULL
                                           AND v.VOUCHER_DATE <= :asOf
            GROUP BY a.ACCOUNT_CODE, a.DISPLAY_NAME, a.ACCOUNT_TYPE, a.BUSINESS_CODE,
                     a.REPORT_GROUP, t.NORMAL_BALANCE
            ORDER BY a.REPORT_GROUP, a.SORT_ORDER
            """, nativeQuery = true)
    List<Object[]> balancesAsOf(@Param("asOf") LocalDate asOf);

}
