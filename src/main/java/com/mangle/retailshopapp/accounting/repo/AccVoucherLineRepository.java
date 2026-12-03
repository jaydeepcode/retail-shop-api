package com.mangle.retailshopapp.accounting.repo;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.mangle.retailshopapp.accounting.model.AccVoucherLine;

@Repository
public interface AccVoucherLineRepository extends JpaRepository<AccVoucherLine, Long> {

    List<AccVoucherLine> findByVoucherIdOrderByLineNo(Long voucherId);

    /**
     * One customer's signed net position across the given accounts — positive
     * means debt, negative means an advance is on file, zero means clear. Used
     * by {@code WaterLedgerPostings} to decide {@code AR_WATER} vs
     * {@code ADV_WATER} before a trip posts (design-ledger.md §11.4, E13/E15).
     *
     * <p>Sealed legs only, matching {@link #openReceivablesOldestFirst} — an
     * interrupted three-step post must stay invisible here exactly as it is to
     * every other balance.
     */
    @Query(value = """
            SELECT COALESCE(SUM(l.DR_AMOUNT - l.CR_AMOUNT), 0)
            FROM acc_voucher_line l
            JOIN acc_voucher v ON v.VOUCHER_ID = l.VOUCHER_ID AND v.SEALED_AT IS NOT NULL
            WHERE l.PARTY_CUST_ID = :customerId AND l.ACCOUNT_CODE IN (:accountCodes)
            """, nativeQuery = true)
    BigDecimal netPosition(@Param("customerId") Integer customerId,
                           @Param("accountCodes") Collection<String> accountCodes);

    /**
     * This customer's currently-open {@code RECEIVABLES} accounts, oldest debt
     * first (#16, next-session-s6.md step 10, design-ledger.md §6.3).
     *
     * <p>"Oldest" is the date the CURRENTLY outstanding balance on THAT account
     * began, not the first charge ever — with legs consumed FIFO and no
     * per-leg allocation stored, that is the same running-balance technique
     * design-domain.md §7.1(b) uses for the legacy tally, just partitioned per
     * {@code ACCOUNT_CODE} instead of collapsed across the whole tab: find the
     * last moment each account's running balance was {@code <= 0}, then the
     * oldest leg dated after that point is where its present debt started.
     *
     * <p>Only {@code SEALED_AT IS NOT NULL} legs count, matching
     * {@code acc_account_balance} (V26) — an interrupted three-step post must
     * stay invisible here exactly as it is to every other balance.
     *
     * <p>{@code REPORT_GROUP = 'RECEIVABLES'} only. {@code ADVANCES} accounts
     * hold what the shop owes the customer, not a debt to collect, so they are
     * never something a settlement allocates AGAINST — only something a
     * surplus is credited TO, which the caller does separately.
     *
     * @return rows of {@code [ACCOUNT_CODE, BALANCE, OLDEST_OPEN_DTTM]},
     *         one per account still owed on, oldest first; an account that is
     *         clear or in credit is absent
     */
    @Query(value = """
            WITH legs AS (
                SELECT l.ACCOUNT_CODE AS account_code, v.VOUCHER_DTTM AS voucher_dttm,
                       v.VOUCHER_ID AS voucher_id, l.LINE_ID AS line_id,
                       (l.DR_AMOUNT - l.CR_AMOUNT) AS signed_amt
                FROM acc_voucher_line l
                JOIN acc_voucher v ON v.VOUCHER_ID = l.VOUCHER_ID AND v.SEALED_AT IS NOT NULL
                JOIN acc_account a ON a.ACCOUNT_CODE = l.ACCOUNT_CODE
                WHERE l.PARTY_CUST_ID = :customerId AND a.REPORT_GROUP = 'RECEIVABLES'
            ),
            run AS (
                SELECT account_code, voucher_dttm, signed_amt,
                       SUM(signed_amt) OVER (PARTITION BY account_code
                           ORDER BY voucher_dttm, voucher_id, line_id) AS running_bal
                FROM legs
            ),
            zero_point AS (
                SELECT account_code, MAX(voucher_dttm) AS cleared_at
                FROM run WHERE running_bal <= 0
                GROUP BY account_code
            ),
            balances AS (
                SELECT account_code, SUM(signed_amt) AS balance
                FROM legs GROUP BY account_code
            )
            SELECT b.account_code, b.balance,
                   (SELECT MIN(r2.voucher_dttm) FROM run r2
                     WHERE r2.account_code = b.account_code
                       AND (z.cleared_at IS NULL OR r2.voucher_dttm > z.cleared_at)) AS oldest_open_dttm
            FROM balances b
            LEFT JOIN zero_point z ON z.account_code = b.account_code
            WHERE b.balance > 0
            ORDER BY oldest_open_dttm ASC
            """, nativeQuery = true)
    List<Object[]> openReceivablesOldestFirst(@Param("customerId") int customerId);

    /**
     * One account's running transaction list, newest first (endpoint 15,
     * design-ledger-api.md §1.4).
     *
     * <p>Same technique as {@code CreditBookRepository.statementOf}: the
     * running balance is a window function over the account's WHOLE sealed
     * history, computed oldest-first in the inner query, and only THEN is the
     * {@code from}/{@code to} window applied and the order reversed for
     * display — a date filter inside the window would make the running figure
     * restart at zero on the page boundary instead of showing the account's
     * actual running balance.
     *
     * <p>Sealed legs only, matching {@link #netPosition} and
     * {@link #openReceivablesOldestFirst}.
     *
     * @return rows of {@code [VOUCHER_ID, VOUCHER_DATE, VOUCHER_DTTM,
     *         NARRATION, SOURCE_TYPE, SOURCE_REF, LINE_ID, DR_AMOUNT,
     *         CR_AMOUNT, PARTY_CUST_ID, LINE_NARRATION, RUNNING_BALANCE]}
     */
    @Query(value = """
            SELECT x.VOUCHER_ID, x.VOUCHER_DATE, x.VOUCHER_DTTM, x.NARRATION, x.SOURCE_TYPE,
                   x.SOURCE_REF, x.LINE_ID, x.DR_AMOUNT, x.CR_AMOUNT, x.PARTY_CUST_ID,
                   x.LINE_NARRATION, x.RUNNING_BALANCE
            FROM (
                SELECT v.VOUCHER_ID, v.VOUCHER_DATE, v.VOUCHER_DTTM, v.NARRATION, v.SOURCE_TYPE,
                       v.SOURCE_REF, l.LINE_ID, l.DR_AMOUNT, l.CR_AMOUNT, l.PARTY_CUST_ID,
                       l.LINE_NARRATION,
                       SUM(l.DR_AMOUNT - l.CR_AMOUNT)
                           OVER (ORDER BY v.VOUCHER_DTTM, v.VOUCHER_ID, l.LINE_ID) AS RUNNING_BALANCE
                FROM acc_voucher_line l
                JOIN acc_voucher v ON v.VOUCHER_ID = l.VOUCHER_ID AND v.SEALED_AT IS NOT NULL
                WHERE l.ACCOUNT_CODE = :accountCode
            ) x
            WHERE (:fromDate IS NULL OR x.VOUCHER_DATE >= :fromDate)
              AND (:toDate IS NULL OR x.VOUCHER_DATE <= :toDate)
            ORDER BY x.VOUCHER_DTTM DESC, x.VOUCHER_ID DESC, x.LINE_ID DESC
            """, nativeQuery = true)
    List<Object[]> accountLedger(@Param("accountCode") String accountCode,
                                 @Param("fromDate") LocalDate fromDate,
                                 @Param("toDate") LocalDate toDate,
                                 Pageable pageable);

    /** How many lines {@link #accountLedger} has, for the page count. */
    @Query(value = """
            SELECT COUNT(*) FROM acc_voucher_line l
            JOIN acc_voucher v ON v.VOUCHER_ID = l.VOUCHER_ID AND v.SEALED_AT IS NOT NULL
            WHERE l.ACCOUNT_CODE = :accountCode
              AND (:fromDate IS NULL OR v.VOUCHER_DATE >= :fromDate)
              AND (:toDate IS NULL OR v.VOUCHER_DATE <= :toDate)
            """, nativeQuery = true)
    long countAccountLedger(@Param("accountCode") String accountCode,
                            @Param("fromDate") LocalDate fromDate,
                            @Param("toDate") LocalDate toDate);

    /**
     * One customer's lines across the named cross-business accounts, newest
     * first (endpoint 16's statement body — the header net position is
     * {@link #netPosition} on the same account set, unbounded by date).
     *
     * @return rows of {@code [VOUCHER_ID, VOUCHER_DATE, ACCOUNT_CODE,
     *         DR_AMOUNT, CR_AMOUNT, LINE_NARRATION]}
     */
    @Query(value = """
            SELECT v.VOUCHER_ID, v.VOUCHER_DATE, l.ACCOUNT_CODE, l.DR_AMOUNT, l.CR_AMOUNT,
                   l.LINE_NARRATION
            FROM acc_voucher_line l
            JOIN acc_voucher v ON v.VOUCHER_ID = l.VOUCHER_ID AND v.SEALED_AT IS NOT NULL
            WHERE l.PARTY_CUST_ID = :customerId AND l.ACCOUNT_CODE IN (:accountCodes)
              AND (:fromDate IS NULL OR v.VOUCHER_DATE >= :fromDate)
              AND (:toDate IS NULL OR v.VOUCHER_DATE <= :toDate)
            ORDER BY v.VOUCHER_DTTM DESC, v.VOUCHER_ID DESC, l.LINE_ID DESC
            """, nativeQuery = true)
    List<Object[]> customerStatementLines(@Param("customerId") int customerId,
                                          @Param("accountCodes") Collection<String> accountCodes,
                                          @Param("fromDate") LocalDate fromDate,
                                          @Param("toDate") LocalDate toDate);

    /**
     * Income less expense, per business, for the P&L (endpoint 13).
     *
     * <p>⚠ FILTERS ON {@code IS_PL = TRUE}, NEVER ON A HARDCODED
     * {@code ACCOUNT_TYPE IN ('INCOME','EXPENSE')} — V21:81-82 is explicit that
     * the P&L query has to read the flag rather than repeat the list, so a
     * future sixth P&L-bearing type needs no change here. The sign is
     * {@code NORMAL_BALANCE}-driven the same way {@code acc_account_balance}
     * (V26) is, so income (normal 'C') and expense (normal 'D') both come out
     * positive here and the service sums them as "income total" / "expense
     * total" rather than netting signed figures itself.
     *
     * @return rows of {@code [BUSINESS_CODE, ACCOUNT_TYPE, AMOUNT]}
     */
    @Query(value = """
            SELECT a.BUSINESS_CODE, t.CODE,
                   CASE t.NORMAL_BALANCE
                        WHEN 'C' THEN SUM(l.CR_AMOUNT - l.DR_AMOUNT)
                        ELSE          SUM(l.DR_AMOUNT - l.CR_AMOUNT)
                   END AS AMOUNT
            FROM acc_voucher_line l
            JOIN acc_voucher      v ON v.VOUCHER_ID = l.VOUCHER_ID AND v.SEALED_AT IS NOT NULL
            JOIN acc_account      a ON a.ACCOUNT_CODE = l.ACCOUNT_CODE
            JOIN ref_account_type t ON t.CODE = a.ACCOUNT_TYPE AND t.IS_PL = TRUE
            WHERE v.VOUCHER_DATE BETWEEN :fromDate AND :toDate
              AND (:business IS NULL OR a.BUSINESS_CODE = :business)
            GROUP BY a.BUSINESS_CODE, t.CODE
            """, nativeQuery = true)
    List<Object[]> profitAndLoss(@Param("fromDate") LocalDate fromDate,
                                 @Param("toDate") LocalDate toDate,
                                 @Param("business") String business);
}
