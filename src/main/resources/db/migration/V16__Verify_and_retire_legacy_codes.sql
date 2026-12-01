-- ============================================================================
-- V16: Gate 2 — verify the backfill, then retire the legacy codes
-- ============================================================================
-- Spec: design-domain.md §6.3 (the V16 row), §3.2 (the SRVTE*/IDEA/VDFN seed
-- mapping), log §8.5 (the date-predicated counts, not a literal).
--
-- Same shape as V14's gate: accumulate every failure, report in full, SIGNAL
-- through a throwaway procedure, then — only if everything passed — retire
-- SARAVATE and switch off the legacy lookup rows.
--
-- ⚠ V28 ALREADY REPOINTED DEFAULT_ROUTE_CODE, SO THIS FILE DOES NOT.
-- design-domain.md's V16 row ends with "insert A1TOPUP as active and set it
-- as DEFAULT_ROUTE_CODE for the operators the client routes through A1."
-- A1TOPUP is already active (V9 seeds it, so V15 could foreign-key it from
-- the start), and V28 section 6 already repoints DEFAULT_ROUTE_CODE for
-- every operator whose only open rate is on A1TOPUP — its own header is
-- explicit: "V16 MUST NOT REDO THIS." What V16 keeps is the SARAVATE
-- retirement and the rc_opt_sw switch-off, both of which are about HISTORY
-- (what the legacy app may still write), not about where a new sale routes.
-- ============================================================================

SELECT 'V16: verifying the backfill...' AS Status;

SET @failures = '';

-- ============================================================================
-- 1. rc_recharge count = MOBL/TV item lines, minus the excluded bad-amount row
-- ============================================================================
-- A global count, not scoped to what THIS migration backfilled: it is
-- equally true of a live sale's own (detail line, rc_recharge row) pair,
-- written together in one transaction by the new counter, so nothing
-- special-cases the coexistence guard here.
SET @recharge_count = (SELECT COUNT(*) FROM rc_recharge);
SET @expected_count = (
    SELECT COUNT(*) FROM rc_txn_details WHERE txn_flg IN ('MOBL', 'TV') AND amount > 0
);
SET @failures = IF(@recharge_count = @expected_count, @failures,
                   CONCAT(@failures, ' |COUNT: got ', @recharge_count, ' want ', @expected_count));

-- ============================================================================
-- 2. SUM(rc_recharge.AMOUNT) = SUM(amount) over those same lines
-- ============================================================================
SET @recharge_sum = (SELECT COALESCE(SUM(AMOUNT), 0) FROM rc_recharge);
SET @expected_sum = (
    SELECT COALESCE(SUM(amount), 0) FROM rc_txn_details
     WHERE txn_flg IN ('MOBL', 'TV') AND amount > 0
);
SET @failures = IF(@recharge_sum = @expected_sum, @failures,
                   CONCAT(@failures, ' |SUM: got ', @recharge_sum, ' want ', @expected_sum));

-- ============================================================================
-- 3. The SARAVATE/A1TOPUP route split, computed live against the source —
--    two date-predicated counts, never a literal (log §8.5)
-- ============================================================================
-- The legacy app keeps writing SRVTE* rows until cutover, so the real split
-- is whatever it is THIS morning, not the 105/9,811 one dump recorded.
SET @saravate_got = (SELECT COUNT(*) FROM rc_recharge WHERE ROUTE_CODE = 'SARAVATE');
SET @saravate_want = (
    SELECT COUNT(*) FROM rc_txn_details d JOIN rc_txn_header h ON h.TXN_ID = d.TXN_ID
     WHERE d.txn_flg IN ('MOBL', 'TV') AND d.amount > 0
       AND TRIM(d.ref_company) LIKE 'SRVTE%'
       AND h.TXN_DTTM < '2026-04-01'
);
SET @failures = IF(@saravate_got = @saravate_want, @failures,
                   CONCAT(@failures, ' |SARAVATE_COUNT: got ', @saravate_got, ' want ', @saravate_want));

SET @a1topup_via_srvte_got = (
    SELECT COUNT(*) FROM rc_recharge WHERE ROUTE_CODE = 'A1TOPUP'
);
SET @a1topup_via_srvte_want = (
    SELECT COUNT(*) FROM rc_txn_details d JOIN rc_txn_header h ON h.TXN_ID = d.TXN_ID
     WHERE d.txn_flg IN ('MOBL', 'TV') AND d.amount > 0
       AND TRIM(d.ref_company) LIKE 'SRVTE%'
       AND h.TXN_DTTM >= '2026-04-01'
);
SET @failures = IF(@a1topup_via_srvte_got = @a1topup_via_srvte_want, @failures,
                   CONCAT(@failures, ' |A1TOPUP_VIA_SRVTE_COUNT: got ', @a1topup_via_srvte_got,
                          ' want ', @a1topup_via_srvte_want));

-- ============================================================================
-- 4. The UNKNOWN-operator count, computed live against the source — never a
--    literal (same reasoning as check 3; design-domain.md's "8,769 + 386 =
--    9,155" was correct on 2026-10-01 and is not correct forever)
-- ============================================================================
SET @unknown_got = (
    SELECT COUNT(*) FROM rc_recharge WHERE OPERATOR_CODE IN ('MOBL_UNKNOWN', 'TVOPR_UNKNOWN')
);
SET @unknown_want = (
    SELECT COUNT(*) FROM rc_txn_details d
     WHERE d.txn_flg IN ('MOBL', 'TV') AND d.amount > 0
       AND (
           NULLIF(TRIM(d.ref_company), '') IS NULL
           OR TRIM(d.ref_company) = 'SRVTE'
       )
);
SET @failures = IF(@unknown_got = @unknown_want, @failures,
                   CONCAT(@failures, ' |UNKNOWN_COUNT: got ', @unknown_got, ' want ', @unknown_want));

-- ============================================================================
-- 5. Zero rows carry a ROUTE_CODE or OPERATOR_CODE outside the ref tables
-- ============================================================================
-- The FKs already guarantee this. Asserted anyway — it is free, and it is
-- the one check that would catch a FK silently missing because ddl-auto
-- substituted Hibernate's own DDL (the same reasoning V27 gives for its own
-- structural checks).
SET @bad_route = (
    SELECT COUNT(*) FROM rc_recharge r
     WHERE NOT EXISTS (SELECT 1 FROM ref_recharge_route rr WHERE rr.CODE = r.ROUTE_CODE)
);
SET @failures = IF(@bad_route = 0, @failures, CONCAT(@failures, ' |BAD_ROUTE: ', @bad_route, ' rows'));

SET @bad_operator = (
    SELECT COUNT(*) FROM rc_recharge r
     WHERE NOT EXISTS (SELECT 1 FROM rc_operator o WHERE o.OPERATOR_CODE = r.OPERATOR_CODE)
);
SET @failures = IF(@bad_operator = 0, @failures, CONCAT(@failures, ' |BAD_OPERATOR: ', @bad_operator, ' rows'));

-- ============================================================================
-- 6. Per-year COUNT/SUM of rc_recharge matches per-year COUNT/SUM of source
-- ============================================================================
-- fy.start.month = 4 (rc_setting), matching the same April convention this
-- whole slice's date boundary uses. A per-year mismatch would mean some
-- year's rows landed on the wrong side of a date comparison somewhere in
-- V15, which a plain total could hide if two years' errors cancelled out.
-- Two independent per-FY aggregates, joined by the FY key rather than
-- correlated per row — ONLY_FULL_GROUP_BY (the server default) rejects a
-- correlated subquery that references the ungrouped RECHARGE_DTTM/TXN_DTTM
-- columns even when it is only used inside the subquery's own WHERE.
--
-- ⚠ THE UNION ITSELF MUST SIT INSIDE ITS OWN DERIVED TABLE, ONE ROW PER
-- MISMATCH, WITH A SINGLE GROUP_CONCAT OUTSIDE IT — NOT ONE GROUP_CONCAT PER
-- BRANCH. Found rehearsing this migration against a copy of the real
-- restore: each branch below used to do its own GROUP_CONCAT (so each branch
-- alone always returns exactly one row), but a plain `UNION` of two
-- one-row results is TWO rows the moment both branches have something to
-- report — a mismatched-but-present year in the first branch and a wholly
-- missing year in the second, which real data (spanning years, not the
-- unit tests' single hand-seeded shape) actually had at once. `SET
-- @year_mismatch = (SELECT ...)` on a two-row result is the same MySQL
-- error 1242 V14's LINE_MIX check had, same cause, same fix: collapse every
-- offending row into one aggregate at the OUTSIDE of the union, not inside
-- each branch of it.
SET @year_mismatch = (
    SELECT GROUP_CONCAT(m.line ORDER BY m.fy)
    FROM (
        SELECT COALESCE(got.fy, want.fy) AS fy,
               CONCAT(COALESCE(got.fy, want.fy),
                      ': got ', COALESCE(got.got_n, 0), '/', COALESCE(got.got_sum, 0),
                      ' want ', COALESCE(want.want_n, 0), '/', COALESCE(want.want_sum, 0)) AS line
        FROM (
            SELECT YEAR(DATE_SUB(r.RECHARGE_DTTM, INTERVAL 3 MONTH)) AS fy,
                   COUNT(*) AS got_n, SUM(r.AMOUNT) AS got_sum
              FROM rc_recharge r
             GROUP BY fy
        ) got
        LEFT JOIN (
            SELECT YEAR(DATE_SUB(h.TXN_DTTM, INTERVAL 3 MONTH)) AS fy,
                   COUNT(*) AS want_n, SUM(d.amount) AS want_sum
              FROM rc_txn_details d JOIN rc_txn_header h ON h.TXN_ID = d.TXN_ID
             WHERE d.txn_flg IN ('MOBL', 'TV') AND d.amount > 0
             GROUP BY fy
        ) want ON want.fy = got.fy
        WHERE COALESCE(got.got_n, 0) <> COALESCE(want.want_n, 0)
           OR COALESCE(got.got_sum, 0) <> COALESCE(want.want_sum, 0)

        UNION ALL

        SELECT want2.fy AS fy,
               CONCAT(want2.fy, ': got 0/0 want ', want2.want_n, '/', want2.want_sum) AS line
        FROM (
            SELECT YEAR(DATE_SUB(h.TXN_DTTM, INTERVAL 3 MONTH)) AS fy,
                   COUNT(*) AS want_n, SUM(d.amount) AS want_sum
              FROM rc_txn_details d JOIN rc_txn_header h ON h.TXN_ID = d.TXN_ID
             WHERE d.txn_flg IN ('MOBL', 'TV') AND d.amount > 0
             GROUP BY fy
        ) want2
        WHERE NOT EXISTS (
            SELECT 1 FROM rc_recharge r2
             WHERE YEAR(DATE_SUB(r2.RECHARGE_DTTM, INTERVAL 3 MONTH)) = want2.fy
        )
    ) m
);
SET @failures = IF(@year_mismatch IS NULL, @failures, CONCAT(@failures, ' |YEAR_MISMATCH:', @year_mismatch));

-- ============================================================================
-- Signal, once, with everything
-- ============================================================================
DROP PROCEDURE IF EXISTS v16_assert;

DELIMITER $$
CREATE PROCEDURE v16_assert(IN p_failures TEXT)
BEGIN
    IF p_failures <> '' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = p_failures;
    END IF;
END$$
DELIMITER ;

SELECT IF(@failures = '', 'V16: all backfill assertions passed',
          CONCAT('V16 Gate 2 FAILED:', @failures)) AS gate_result;

CALL v16_assert(IF(@failures = '', '', LEFT(CONCAT('V16 Gate 2 FAILED:', @failures), 128)));
DROP PROCEDURE v16_assert;

-- ============================================================================
-- Only if every assertion above passed: retire the legacy codes
-- ============================================================================
-- RETIRED_ON is the run date, never D (log §8.5/§12): IS_ACTIVE=0 does the
-- real work and the date is descriptive, so nothing here needs to know the
-- go-live date in advance. Guarded on IS_ACTIVE=TRUE so a retry does not
-- overwrite RETIRED_ON with a later date.
UPDATE ref_recharge_route
   SET IS_ACTIVE = FALSE, RETIRED_ON = CURDATE()
 WHERE CODE = 'SARAVATE' AND IS_ACTIVE = TRUE;

-- The legacy lookup stops offering SRVTE* in the legacy app's own picker.
-- rc_txn_details.ref_company is never rewritten — it stays a frozen legacy
-- column, read once by V15 and never again (design-domain.md §3.2).
UPDATE rc_option_lookup_dtl
   SET rc_opt_sw = 0
 WHERE rc_option LIKE 'SRVTE%' AND rc_opt_sw = 1;

SELECT 'V16: complete.' AS Status;
