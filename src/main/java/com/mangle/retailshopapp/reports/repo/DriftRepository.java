package com.mangle.retailshopapp.reports.repo;

import java.time.LocalDate;
import java.util.List;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import com.mangle.retailshopapp.accounting.model.AccVoucher;

/**
 * The six drift/imbalance checks of design-ledger.md §6.4, as native queries
 * (endpoint 17, decided 2026-12-03 — next-session-s7-reports.md: a plain
 * repository, not a new migration's views, because unlike
 * {@code acc_account_balance} (V26) nothing else in the application needs to
 * read these same definitions as a view or a trigger gate. design-ledger-api.md
 * §1.4's claim that "endpoint 17 shares its definitions with the migration
 * gates, because V29 ships them as views" does not hold against the real
 * migration directory: the real V27 only checks column existence/types and the
 * real V29 is about failure retries, and neither is this. V26 justifies a view
 * because three consumers read the identical balance arithmetic; these six
 * checks have exactly one consumer today.
 *
 * <p>Piggybacks on {@code Repository<AccVoucher, Long>} for the same reason
 * {@code AccBalanceRepository} piggybacks on {@code AccAccount}: every method
 * here is a {@code @Query}, and Spring Data needs an entity type parameter to
 * build the repository bean even though none of these queries is scoped to
 * one voucher.
 */
public interface DriftRepository extends Repository<AccVoucher, Long> {

    /**
     * Query 1: every voucher balances and is sealed. A leg mismatch and an
     * unsealed voucher are reported the same shape ({@code dr = cr = 0} for
     * the latter, since an interrupted post has nothing to compare).
     */
    @Query(value = """
            SELECT v.VOUCHER_ID, SUM(l.DR_AMOUNT) dr, SUM(l.CR_AMOUNT) cr
            FROM acc_voucher v JOIN acc_voucher_line l ON l.VOUCHER_ID = v.VOUCHER_ID
            GROUP BY v.VOUCHER_ID HAVING dr <> cr
            UNION ALL
            SELECT VOUCHER_ID, 0, 0 FROM acc_voucher WHERE SEALED_AT IS NULL
            """, nativeQuery = true)
    List<Object[]> unbalancedOrUnsealedVouchers();

    /** Query 2: the whole ledger nets to zero. */
    @Query(value = "SELECT COALESCE(SUM(DR_AMOUNT) - SUM(CR_AMOUNT), 0) FROM acc_voucher_line",
           nativeQuery = true)
    java.math.BigDecimal ledgerNetBalance();

    /**
     * Query 3: water's cached {@code balance_amount} agrees with
     * {@code AR_WATER}, per customer.
     *
     * <p>⚠ DELIBERATELY NOT SCOPED TO {@code >= goLiveDate}. The cache is a
     * running total that carries its opening balance forward, so bounding it
     * by date would compare a since-D ledger movement against an all-time
     * cached figure and manufacture drift that is not there (design-ledger.md
     * §6.4's own note).
     */
    @Query(value = """
            SELECT c.cust_id, c.cached_balance, COALESCE(g.ledger_balance, 0) AS ledger_balance
            FROM (
                SELECT w.cust_id,
                       SUBSTRING_INDEX(GROUP_CONCAT(w.balance_amount
                           ORDER BY w.trip_date_time DESC, w.id DESC), ',', 1) + 0
                         AS cached_balance
                FROM wt_purchase_details w GROUP BY w.cust_id
            ) c
            LEFT JOIN (
                SELECT l.PARTY_CUST_ID AS cust_id, SUM(l.DR_AMOUNT - l.CR_AMOUNT) AS ledger_balance
                FROM acc_voucher_line l
                JOIN acc_voucher v ON v.VOUCHER_ID = l.VOUCHER_ID AND v.SEALED_AT IS NOT NULL
                WHERE l.ACCOUNT_CODE = 'AR_WATER' GROUP BY l.PARTY_CUST_ID
            ) g ON g.cust_id = c.cust_id
            WHERE c.cached_balance <> COALESCE(g.ledger_balance, 0)
            """, nativeQuery = true)
    List<Object[]> waterBalanceDrift();

    /**
     * Query 4: recharge's cached {@code txn_total_amt} agrees with its sale
     * voucher — post-go-live rows only, since nothing before D was ever
     * posted.
     */
    @Query(value = """
            SELECT h.TXN_ID, h.txn_total_amt, SUM(l.DR_AMOUNT) AS voucher_dr
            FROM rc_txn_header h
            JOIN acc_voucher      v ON v.SOURCE_REF = CONCAT('rc_txn_header#', h.TXN_ID)
                                    AND v.SEALED_AT IS NOT NULL
            JOIN acc_voucher_line l ON l.VOUCHER_ID = v.VOUCHER_ID AND l.DR_AMOUNT > 0
            WHERE h.TXN_DTTM >= :goLiveDate
            GROUP BY h.TXN_ID, h.txn_total_amt HAVING h.txn_total_amt <> SUM(l.DR_AMOUNT)
            """, nativeQuery = true)
    List<Object[]> rechargeAmountDrift(@Param("goLiveDate") LocalDate goLiveDate);

    /**
     * Query 5: an operational money row with no voucher at all — the
     * silent-miss detector (§5.3 / risk R1). While the legacy client is still
     * writing recharge sales this returns every one of them, and its count is
     * the honest measure of how far the ledger is from authoritative for
     * Recharge.
     */
    @Query(value = """
            SELECT h.TXN_ID, h.TXN_DTTM, h.txn_total_amt
            FROM rc_txn_header h
            WHERE h.TXN_DTTM >= :goLiveDate
              AND NOT EXISTS (SELECT 1 FROM acc_voucher v
                              WHERE v.SOURCE_REF = CONCAT('rc_txn_header#', h.TXN_ID))
            """, nativeQuery = true)
    List<Object[]> missingVouchers(@Param("goLiveDate") LocalDate goLiveDate);

    /** Query 6: the float face table has not drifted from the float GL account. */
    @Query(value = """
            SELECT a.ACCOUNT_CODE, b.BALANCE AS gl_cost, m.cost_sum
            FROM acc_account a
            JOIN acc_account_balance b ON b.ACCOUNT_CODE = a.ACCOUNT_CODE
            JOIN (SELECT ACCOUNT_CODE, SUM(COST_DELTA) cost_sum FROM acc_float_movement
                  GROUP BY ACCOUNT_CODE) m ON m.ACCOUNT_CODE = a.ACCOUNT_CODE
            WHERE a.OPERATOR_CODE IS NOT NULL AND b.BALANCE <> m.cost_sum
            """, nativeQuery = true)
    List<Object[]> floatDrift();
}
