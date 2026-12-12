-- ============================================================================
-- V40: BANK_FATHER_HDFC and BANK_FATHER_ICICI — two more of the father's
--      personal banks, alongside the existing BANK_FATHER (SBI)
-- ============================================================================
-- ⚠ THE CAP MOVES WITH THIS FILE. spring.flyway.target went 39 -> 40 in
-- application.properties and application-container.properties, owner decision
-- 2026-12-11 (recharge-technical-decisions.md §29). Recorded here rather than
-- in a commit message alone, per OWNER-GATE.md: raising the cap is a
-- deliberate act and never a side effect of adding a file.
--
-- WHAT THIS SESSION ADDS. The owner funds float top-ups and day-to-day
-- expenses from more than one personal bank. V21 already seeds BANK_JANATA
-- ("Janata Sahakari Bank", the father's) and BANK_FATHER ("Bank-Father (SBI)",
-- also the father's — see design-ledger.md §2.2, log §10.6). Two more of the
-- father's accounts, at HDFC and ICICI, need the same standing: available
-- wherever an account is picked from the live chart of accounts rather than a
-- hardcoded list — `/recharge/float`'s payer picker (floatComponent
-- paidFromAccounts) and `/accounts/expenses`'/`/accounts/close`'s "Other
-- source" disclosure (both read GET /accounts, never a compiled-in list —
-- design-domain.md, close.component.ts:291-295, expenses.component.ts:57-68).
--
-- NEW CODES, NOT A RENAME OF BANK_FATHER. ACCOUNT_CODE never changes once
-- seeded (V21's own header), so BANK_FATHER stays the SBI account rather than
-- becoming ambiguous. Two new codes follow BANK_FATHER's own naming, the one
-- precedent for "a second/third personal bank for the same family member" —
-- BANK_JANATA's bare bank-name code predates that convention and is not a
-- second template to match.
--
-- ASSET / SHARED / CASH_AND_BANK, IS_RECONCILABLE/ALLOW_MANUAL = TRUE,
-- REQUIRES_PARTY = FALSE — copied verbatim from BANK_FATHER's own row (V21),
-- the other three personal banks, and BANK_JANATA: a personal bank account
-- used for shop money has the exact same shape as the ones already seeded.
--
-- SORT_ORDER 156/157 sit directly after BANK_FATHER (155) and before
-- UPI_CLEARING (160) — next to the other father accounts, inside the bank
-- block V21 already laid out.
-- ============================================================================

SELECT 'V40: seeding BANK_FATHER_HDFC and BANK_FATHER_ICICI...' AS Status;

-- WHERE NOT EXISTS rather than INSERT IGNORE, following V21/V34/V38/V39's own
-- seeding pattern: IGNORE would also swallow a genuine failure, such as a
-- violated foreign key onto ref_account_type or ref_business, and report
-- success.
INSERT INTO acc_account (ACCOUNT_CODE, DISPLAY_NAME, ACCOUNT_TYPE, BUSINESS_CODE, REPORT_GROUP,
                         IS_RECONCILABLE, ALLOW_MANUAL, REQUIRES_PARTY, SORT_ORDER, NOTE)
SELECT src.* FROM (
  SELECT 'BANK_FATHER_HDFC' AS ACCOUNT_CODE, 'Bank-Father (HDFC)' AS DISPLAY_NAME,
         'ASSET' AS ACCOUNT_TYPE, 'SHARED' AS BUSINESS_CODE, 'CASH_AND_BANK' AS REPORT_GROUP,
         TRUE AS IS_RECONCILABLE, TRUE AS ALLOW_MANUAL, FALSE AS REQUIRES_PARTY,
         156 AS SORT_ORDER, NULL AS NOTE
  UNION ALL
  SELECT 'BANK_FATHER_ICICI', 'Bank-Father (ICICI)',
         'ASSET', 'SHARED', 'CASH_AND_BANK',
         TRUE, TRUE, FALSE,
         157, NULL
) AS src
WHERE NOT EXISTS (SELECT 1 FROM acc_account a WHERE a.ACCOUNT_CODE = src.ACCOUNT_CODE);

-- The gate V21/V34/V38/V39's own seeds do not get: this file exists for two
-- rows, so if both are not there afterwards the migration has failed whatever
-- Flyway says.
SET @ok = (
    SELECT COUNT(*) FROM acc_account
    WHERE ACCOUNT_CODE IN ('BANK_FATHER_HDFC', 'BANK_FATHER_ICICI')
      AND ACCOUNT_TYPE = 'ASSET' AND ALLOW_MANUAL = TRUE AND IS_ACTIVE = TRUE
);
-- MESSAGE_TEXT is capped at 128 characters and MySQL hard-errors above it, per
-- V32's header.
SET @msg = IF(@ok = 2, '',
    'V40 FAILED: BANK_FATHER_HDFC/BANK_FATHER_ICICI are not two active manual ASSET accounts');

-- The DELIMITER wrapper is V27's pattern, not decoration: without it Flyway's
-- parser ends the statement at the first semicolon inside the body.
DROP PROCEDURE IF EXISTS v40_assert;

DELIMITER $$
CREATE PROCEDURE v40_assert(IN p_failure TEXT)
BEGIN
    IF p_failure <> '' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = p_failure;
    END IF;
END$$
DELIMITER ;

CALL v40_assert(@msg);
DROP PROCEDURE v40_assert;

SELECT 'V40: complete.' AS Status;
