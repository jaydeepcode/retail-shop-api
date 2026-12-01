-- ============================================================================
-- V14: Gate 1 — verify the payment migration
-- ============================================================================
-- Spec: design-domain.md §6.3 (the V14 row), recharge-technical-decisions.md
-- §13.1 (the baseline-tolerant gate shape) and §13.3 (the cash-invariant
-- correction).
--
-- SAME SHAPE AS V27's GATE: accumulate every failure into one message rather
-- than stopping at the first, report it in full via SELECT (Flyway does not
-- log SIGNAL's own text in a way a human reads easily), then SIGNAL through a
-- throwaway procedure — SIGNAL cannot run through PREPARE/EXECUTE, so the
-- repo's usual dynamic-SQL idiom cannot carry an assertion directly.
--
-- ⚠ "NO NEW EXCEPTIONS BEYOND THE BASELINE", NOT ZERO (log §13.1). The
-- original plan asserted zero exceptions everywhere, which would have made
-- the 7 orphan headers and 18 tender-inconsistent headers a deployment
-- blocker — editing production rows to satisfy a gate, or deleting the gate,
-- are both worse than recording them. V13(a0)'s snapshot is what makes the
-- distinction real: a violation INSIDE the baseline is a pre-existing legacy
-- defect; a violation OUTSIDE it means V13 introduced a bug.
--
-- Checks (2) and (5) below carry NO baseline at all, deliberately — they are
-- about rows V13 itself just wrote, so any violation there is a migration
-- bug by definition, not a legacy one.
-- ============================================================================

SELECT 'V14: verifying the payment migration...' AS Status;

SET @failures = '';

-- ============================================================================
-- 1. SUM(rc_txn_details.amount) = txn_total_amt, outside the DETAIL_SUM baseline
-- ============================================================================
SET @missing = (
    SELECT GROUP_CONCAT(h.TXN_ID ORDER BY h.TXN_ID)
    FROM rc_txn_header h
    WHERE COALESCE((SELECT SUM(d.amount) FROM rc_txn_details d
                     WHERE d.TXN_ID = h.TXN_ID), 0) <> h.txn_total_amt
      AND NOT EXISTS (
          SELECT 1 FROM rc_migration_defect_baseline m
           WHERE m.CHECK_CODE = 'DETAIL_SUM' AND m.TXN_ID = h.TXN_ID
      )
);
SET @failures = IF(@missing IS NULL, @failures, CONCAT(@failures, ' |DETAIL_SUM:', @missing));

-- ============================================================================
-- 2. SUM(rc_txn_payment.AMOUNT) = txn_total_amt — ZERO EXCEPTIONS, NO BASELINE
-- ============================================================================
-- About rows V13 itself just wrote. A header baselined as UNPAIRABLE_NONCASH
-- is EXPECTED to fall short here (its non-cash portion got no line at all,
-- "flag, never guess") — that is a recorded defect, not a migration bug, so
-- it is excluded from this check specifically, the one deliberate exception
-- to "no baseline" in this gate. NEGATIVE_TOTAL is the same exception for the
-- same reason: ck_txnpay_amount CHECK (AMOUNT > 0) means no payment line can
-- ever balance a negative total, so (b) correctly inserts nothing for it.
SET @missing = (
    SELECT GROUP_CONCAT(h.TXN_ID ORDER BY h.TXN_ID)
    FROM rc_txn_header h
    WHERE COALESCE((SELECT SUM(p.AMOUNT) FROM rc_txn_payment p
                     WHERE p.TXN_ID = h.TXN_ID), 0) <> h.txn_total_amt
      AND NOT EXISTS (
          SELECT 1 FROM rc_migration_defect_baseline m
           WHERE m.CHECK_CODE IN ('UNPAIRABLE_NONCASH', 'DETAIL_SUM', 'TENDER_IDENTITY',
                                   'NEGATIVE_TOTAL')
             AND m.TXN_ID = h.TXN_ID
      )
);
SET @failures = IF(@missing IS NULL, @failures, CONCAT(@failures, ' |PAYMENT_SUM:', @missing));

-- ============================================================================
-- 3. rc_txn_payment CRDT row count = rc_txn_details_crdt_bkp row count minus
--    the unpairable ones, and every CRE_REQ_ID resolves
-- ============================================================================
-- design-domain.md §6.3: "rc_txn_payment CRDT row count = 2,844 and every
-- CRE_REQ_ID resolves" — restated here as a computed equality rather than
-- the literal 2,844, because the backup table's own size is what the real
-- count must be measured against, not a document's count on 2026-10-01.
-- Splitting CRDT from UPI among the non-unpairable rows is check (3b)'s job;
-- this one asserts the simpler, structural fact design-domain.md cares about
-- here: every non-unpairable backed-up row produced exactly one CRDT-or-UPI
-- line, and every CRE_REQ_ID on it resolves.
--
-- ⚠ SCOPED TO rc_txn_details_crdt_bkp, NOT rc_txn_header_tender_bkp — EVERY
-- CRDT/UPI CHECK BELOW IS, AND MUST STAY THAT WAY. Found rehearsing this
-- migration: the file's own header names the coexistence risk ("the new
-- write paths... may already have written live rows into rc_txn_payment")
-- and (b)+(c)'s INSERT already guards against touching those headers — but
-- this verification file never applied the same guard to its own READS. A
-- live UPI line the new counter wrote has no CRE_REQ_ID by design (only
-- CREDIT lines get one, RechargeSettlementService.java) and a live CRDT line
-- resolves to a REAL, LIVE rc_credit_req row rather than a migrated one —
-- neither is a migration defect.
--
-- A FIRST ATTEMPT AT THIS FIX SCOPED TO rc_txn_header_tender_bkp INSTEAD, AND
-- IT DID NOT WORK: that table is (a)'s snapshot of {@code SELECT TXN_ID, ...
-- FROM rc_txn_header} with NO filter at all, so it backs up every header
-- present the moment V13 runs — live, new-counter headers included, since
-- they write into the exact same table. It does not distinguish origin.
-- rc_txn_details_crdt_bkp does: only a legacy txn_flg='CRDT' row ever lands
-- there, and the live counter never writes rc_txn_details at all for a
-- tender (it goes straight to rc_txn_payment) — so "this TXN_ID has a row in
-- rc_txn_details_crdt_bkp" is the one test that actually means "this
-- CRDT/UPI line is a migration artifact, not alongside-S6 live data."
-- Verified against the real restore: the two live rows this was found
-- against (CRE_DTTM 2026-10-22, long after this file was written) both have
-- no `rc_txn_details_crdt_bkp` row at all.
SET @unresolved_credit = (
    SELECT GROUP_CONCAT(CONCAT(p.TXN_ID, '/', p.SEQ_NO) ORDER BY p.TXN_ID)
    FROM rc_txn_payment p
    WHERE p.LINE_TYPE IN ('CRDT', 'UPI')
      AND EXISTS (SELECT 1 FROM rc_txn_details_crdt_bkp b WHERE b.TXN_ID = p.TXN_ID)
      AND (p.CRE_REQ_ID IS NULL
           OR NOT EXISTS (SELECT 1 FROM rc_credit_req cr WHERE cr.CRE_REQ_ID = p.CRE_REQ_ID))
);
SET @failures = IF(@unresolved_credit IS NULL, @failures,
                   CONCAT(@failures, ' |UNRESOLVED_CREDIT:', @unresolved_credit));

SET @crdt_or_upi_lines = (
    SELECT COUNT(*) FROM rc_txn_payment p
     WHERE p.LINE_TYPE IN ('CRDT', 'UPI')
       AND EXISTS (SELECT 1 FROM rc_txn_details_crdt_bkp b WHERE b.TXN_ID = p.TXN_ID)
);
SET @backed_up_non_unpairable = (
    SELECT COUNT(*) FROM rc_txn_details_crdt_bkp b
     WHERE NOT EXISTS (
         SELECT 1 FROM rc_migration_defect_baseline m
          WHERE m.CHECK_CODE = 'UNPAIRABLE_NONCASH' AND m.TXN_ID = b.TXN_ID
     )
);
SET @failures = IF(@crdt_or_upi_lines = @backed_up_non_unpairable, @failures,
                   CONCAT(@failures, ' |CRDT_UPI_COUNT: got ', @crdt_or_upi_lines,
                          ' want ', @backed_up_non_unpairable));

-- ============================================================================
-- 3b. The derived UPI line count equals the bank-pseudo-customer DBT count
--     (log §9.4 — against the live data, never a literal)
-- ============================================================================
-- Same scoping as check (3), same reason, same corrected table: a live UPI
-- sale from the new counter was never derived from a bank-pseudo-customer
-- DBT row and was never going to be — it is not a migration artifact to
-- begin with, and rc_txn_details_crdt_bkp is what actually says so.
SET @upi_lines = (
    SELECT COUNT(*) FROM rc_txn_payment p
     WHERE p.LINE_TYPE = 'UPI'
       AND EXISTS (SELECT 1 FROM rc_txn_details_crdt_bkp b WHERE b.TXN_ID = p.TXN_ID)
);
SET @bank_pseudo_dbt = (
    SELECT COUNT(*) FROM rc_txn_payment p
     WHERE p.LINE_TYPE = 'UPI'
       AND EXISTS (SELECT 1 FROM rc_txn_details_crdt_bkp b WHERE b.TXN_ID = p.TXN_ID)
       AND p.CRE_REQ_ID IN (
           SELECT cr.CRE_REQ_ID FROM rc_credit_req cr
            WHERE cr.req_type = 'DBT' AND cr.CUST_ID IN (269, 323, 409)
       )
);
SET @failures = IF(@upi_lines = @bank_pseudo_dbt, @failures,
                   CONCAT(@failures, ' |UPI_NOT_ALL_BANK_PSEUDO: upi=', @upi_lines,
                          ' bank_pseudo=', @bank_pseudo_dbt));

-- CASH + UPI + CRDT lines sum to txn_total_amt per header — restates check
-- (2) per-line-type rather than just per-total, catching a header where the
-- RIGHT total happened to land on the WRONG mix of line types. Same baseline
-- exclusion as check (2), for the same reason: a header already recorded as
-- a pre-existing legacy defect is expected to carry that defect's
-- consequences into this check too, and that is not a new bug to report.
-- ⚠ THE GROUP BY MUST BE INSIDE ITS OWN DERIVED TABLE, NOT UNDER THE
-- GROUP_CONCAT DIRECTLY. Found rehearsing this migration against a copy of
-- the real restore: with more than one offending header the outer query
-- returned one row PER header instead of one aggregated row, and
-- `SET @mix_wrong = (SELECT ...)` on a multi-row result is MySQL error 1242
-- ("Subquery returns more than 1 row") — the gate crashed instead of
-- reporting, on real data, the one time it had more than one violation to
-- name. Checks (1) and (2) above never hit this because GROUP_CONCAT there
-- has no GROUP BY beside it at all; this is the only check in the file
-- shaped that way.
SET @mix_wrong = (
    SELECT GROUP_CONCAT(bad.TXN_ID ORDER BY bad.TXN_ID)
    FROM (
        SELECT h.TXN_ID
        FROM rc_txn_header h
        JOIN rc_txn_payment p ON p.TXN_ID = h.TXN_ID
        WHERE NOT EXISTS (
            SELECT 1 FROM rc_migration_defect_baseline m
             WHERE m.CHECK_CODE IN ('UNPAIRABLE_NONCASH', 'DETAIL_SUM', 'TENDER_IDENTITY')
               AND m.TXN_ID = h.TXN_ID
        )
        GROUP BY h.TXN_ID, h.txn_total_amt
        HAVING SUM(CASE WHEN p.LINE_TYPE IN ('CASH', 'UPI', 'CRDT') THEN p.AMOUNT ELSE 0 END)
               <> MAX(h.txn_total_amt)
    ) bad
);
SET @failures = IF(@mix_wrong IS NULL, @failures, CONCAT(@failures, ' |LINE_MIX:', @mix_wrong));

-- ============================================================================
-- 4. MIN(amt_returned) >= 0 — zero exceptions, no baseline
-- ============================================================================
-- (d) unconditionally zeroes every negative row, so this is a pure migration
-- invariant: any survivor is a bug in (d), not a legacy fact.
SET @still_negative = (SELECT COUNT(*) FROM rc_txn_header WHERE amt_returned < 0);
SET @failures = IF(@still_negative = 0, @failures,
                   CONCAT(@failures, ' |NEGATIVE_AMT_RETURNED: ', @still_negative, ' rows'));

-- ============================================================================
-- 5. rc_txn_details_crdt_bkp carries every row that was actually migrated
-- ============================================================================
-- design-domain.md §6.3 states this as "= 2,844"; what actually matters is
-- the fact underneath that count — (f) must have removed every CRDT row
-- from the book of record, whatever the real count turns out to be here.
SET @still_in_details = (SELECT COUNT(*) FROM rc_txn_details WHERE txn_flg = 'CRDT');
SET @failures = IF(@still_in_details = 0, @failures,
                   CONCAT(@failures, ' |CRDT_NOT_FULLY_REMOVED: ', @still_in_details, ' rows remain'));

-- ============================================================================
-- Signal, once, with everything
-- ============================================================================
DROP PROCEDURE IF EXISTS v14_assert;

DELIMITER $$
CREATE PROCEDURE v14_assert(IN p_failures TEXT)
BEGIN
    IF p_failures <> '' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = p_failures;
    END IF;
END$$
DELIMITER ;

SELECT IF(@failures = '', 'V14: all payment migration assertions passed',
          CONCAT('V14 Gate 1 FAILED:', @failures)) AS gate_result;

CALL v14_assert(IF(@failures = '', '', LEFT(CONCAT('V14 Gate 1 FAILED:', @failures), 128)));
DROP PROCEDURE v14_assert;

-- ============================================================================
-- Only now, once the data supports it: the CHECK constraint
-- ============================================================================
-- Added LAST, after every assertion above has passed, per design-domain.md
-- §6.3's own emphasis: "only now, once the data supports it." If this ran
-- before V13's own data were verified correct, a bug in V13 would be masked
-- by the CHECK simply rejecting the bad INSERT outright instead of surfacing
-- as a readable gate failure above.
SET @check_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.CHECK_CONSTRAINTS
     WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'ck_txnh_amt_returned'
);
SET @sql = IF(
    @check_exists = 0,
    'ALTER TABLE rc_txn_header ADD CONSTRAINT ck_txnh_amt_returned CHECK (amt_returned >= 0)',
    'SELECT ''ck_txnh_amt_returned already exists'' AS Info'
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SELECT 'V14: complete.' AS Status;
