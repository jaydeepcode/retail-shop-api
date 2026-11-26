-- ============================================================================
-- V35: Opening balance prerequisites
-- ============================================================================
-- Spec: design-ledger.md §7.1/§8.1 (its "V28" row), design-ledger-api.md §1.5/§5.
--
-- ⚠ THE REAL NEXT VERSION, CHECKED AGAINST THE DIRECTORY, NOT ASSUMED.
-- next-session-s6.md warns explicitly not to trust a stale V35/V36: this
-- migration-number has moved five times across the planning documents as
-- other work claimed the numbers ahead of it (V20's operator merge, V28's
-- counter prerequisites, V29's retry uniqueness, and now V13-V19 themselves
-- landing below the ledger chain instead of before it). The actual head when
-- this file was written is V34, so this is V35 — found by listing the
-- directory, not by trusting any document's number.
--
-- STRUCTURAL ONLY — IT DOES NOT POST THE OPENING JOURNAL. design-ledger.md
-- §7.1: "D is recorded, not planned." The nine counted figures cannot be known
-- at migration time, and hand-editing SQL on go-live morning is the one thing
-- this whole plan exists to avoid. The journal is posted by
-- POST /accounts/opening-balances (design-ledger-api.md §1.5), which this
-- migration only asserts the ground is ready for:
--
--   1. every account the opening call will need exists and is active;
--   2. ref_voucher_source carries OPENING (already true — V21 seeded it;
--      asserted here anyway so a future edit that removed it fails loudly);
--   3. no voucher exists yet — the opening journal must be the ledger's
--      first entry.
--
-- ⚠ A SECOND MIGRATION, VERIFYING THE JOURNAL AFTER IT IS POSTED, IS
-- DELIBERATELY NOT HERE. design-ledger.md's own §8.1 table names one
-- ("V29__Verify_opening_balances.sql", in its numbering) that "runs after the
-- opening call rather than before it" and "asserts shape, not figures" —
-- exactly one sealed OPENING voucher, DR=CR, the ledger nets to zero, one
-- reconciliation row per reconcilable account. That assertion is about data
-- that does not exist until the real call succeeds on go-live day itself, so
-- it cannot be written now and is go-live-day runbook work, not this
-- session's. next-session-s6.md step 11 folds it into "run the gates for
-- real" rather than naming a separate file, which is the authority this
-- migration follows.
--
-- SAFE ALONGSIDE THE LEGACY WRITER: every check below is a read.
-- ============================================================================

SELECT 'V35: verifying the opening-balance prerequisites...' AS Status;

SET @failures = '';

-- ============================================================================
-- 1. Every account the opening call needs exists and is active
-- ============================================================================
-- The full set OpeningBalanceService touches: every account counted on
-- (CASH_SAFE, the four banks, the four floats), the three tills and
-- UPI_CLEARING (opened at a known figure rather than a counted one), the
-- four subledger accounts (split by sign, never netted), and OWNERS_EQUITY
-- for the residual.
SET @missing = (
    SELECT GROUP_CONCAT(x.code ORDER BY x.code)
    FROM (
        SELECT 'CASH_SAFE' AS code UNION ALL SELECT 'BANK_JANATA'
        UNION ALL SELECT 'BANK_SELF'      UNION ALL SELECT 'BANK_WIFE'
        UNION ALL SELECT 'BANK_FATHER'    UNION ALL SELECT 'FLOAT_ARTL'
        UNION ALL SELECT 'FLOAT_RJIO'     UNION ALL SELECT 'FLOAT_VI'
        UNION ALL SELECT 'FLOAT_A1TOPUP'  UNION ALL SELECT 'CASH_WATER'
        UNION ALL SELECT 'CASH_RECHARGE'  UNION ALL SELECT 'CASH_TICKET'
        UNION ALL SELECT 'UPI_CLEARING'   UNION ALL SELECT 'AR_RECHARGE'
        UNION ALL SELECT 'ADV_RECHARGE'   UNION ALL SELECT 'AR_WATER'
        UNION ALL SELECT 'ADV_WATER'      UNION ALL SELECT 'OWNERS_EQUITY'
    ) x
    WHERE NOT EXISTS (
        SELECT 1 FROM acc_account a WHERE a.ACCOUNT_CODE = x.code AND a.IS_ACTIVE = TRUE
    )
);
SET @failures = IF(@missing IS NULL, @failures, CONCAT(@failures, ' |MISSING_ACCOUNT:', @missing));

-- ============================================================================
-- 2. ref_voucher_source carries OPENING
-- ============================================================================
SET @missing = (
    SELECT 'OPENING' FROM (SELECT 1) d
     WHERE NOT EXISTS (SELECT 1 FROM ref_voucher_source WHERE CODE = 'OPENING')
);
SET @failures = IF(@missing IS NULL, @failures, CONCAT(@failures, ' |MISSING_SOURCE:', @missing));

-- ============================================================================
-- 3. No voucher exists yet
-- ============================================================================
SET @voucher_count = (SELECT COUNT(*) FROM acc_voucher);
SET @failures = IF(@voucher_count = 0, @failures,
                   CONCAT(@failures, ' |VOUCHERS_ALREADY_EXIST: ', @voucher_count, ' rows'));

-- ============================================================================
-- Signal, once, with everything
-- ============================================================================
DROP PROCEDURE IF EXISTS v35_assert;

DELIMITER $$
CREATE PROCEDURE v35_assert(IN p_failures TEXT)
BEGIN
    IF p_failures <> '' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = p_failures;
    END IF;
END$$
DELIMITER ;

SELECT IF(@failures = '', 'V35: ready for the opening-balance call',
          CONCAT('V35 FAILED:', @failures)) AS gate_result;

CALL v35_assert(IF(@failures = '', '', LEFT(CONCAT('V35 FAILED:', @failures), 128)));
DROP PROCEDURE v35_assert;

SELECT 'V35: complete.' AS Status;
