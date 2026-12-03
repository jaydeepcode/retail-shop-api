package com.mangle.retailshopapp.accounting.repo;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;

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
}
