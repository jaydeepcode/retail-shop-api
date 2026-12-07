-- ============================================================================
-- V38: FLOAT_FACE_ADJUSTMENT — the wash account a face-only correction posts
--      against
-- ============================================================================
-- ⚠ THE CAP MOVES WITH THIS FILE. spring.flyway.target went 37 -> 38 in
-- application.properties and application-container.properties, owner decision
-- 2026-12-07 (recharge-technical-decisions.md §24/§25,
-- next-session-float-two-way-correction.md). Recorded here rather than in a
-- commit message alone, per OWNER-GATE.md: raising the cap is a deliberate act
-- and never a side effect of adding a file. The cap's stated purpose — keeping
-- V13-V19 out — is unaffected: those are still below this version and still do
-- not exist as files.
--
-- WHAT THIS SESSION BUILDS. §24 found that endpoint 4 (closeAccount) can never
-- correct a float's face-value ledger when the books run ahead of the operator
-- portal: a PURCHASE only ever adds face, and the one precedent for moving a
-- float's face independent of its cost basis (MOVEMENT_TYPE = 'ADJUST') is used
-- exactly once, as OpeningBalanceService's one-time seed, with no endpoint
-- exposing it since. This session adds explained.reason = 'FACE_ADJUSTMENT' to
-- endpoint 4 to fill that gap — see LedgerCloseService.postFaceAdjustment.
--
-- WHY A NEW ACCOUNT, AND WHY IT ALWAYS NETS TO ZERO. Decided with the owner
-- 2026-12-07: a FACE_ADJUSTMENT never changes any real account's GL balance —
-- it is a face-side-only, zero-cost-impact move (COST_DELTA = 0 on the
-- acc_float_movement row), because the float being corrected never actually
-- received or lost real cash; the drift is structural (a data-entry split
-- error, WA residue, or similar), not a missed transaction. But every
-- acc_float_movement row's VOUCHER_ID is NOT NULL (design-ledger.md §3.2) and
-- LedgerPostingService.validate requires every voucher to carry at least two
-- balanced legs (:186-207) — there is no such thing as a voucherless movement
-- or a one-legged voucher. So the correction still posts a real JOURNAL, but
-- both its legs land on THIS account, for the same amount: Dr
-- FLOAT_FACE_ADJUSTMENT / Cr FLOAT_FACE_ADJUSTMENT. That satisfies "balances,
-- >= 2 legs" while genuinely moving nothing — the account's own balance stays
-- 0.00 forever, and the voucher exists purely as the timestamped audit record
-- the ledger's posting rules require.
--
-- WHY ASSET / FLOAT, NOT INCOME OR EXPENSE. Grouped with the four float
-- accounts (V21: FLOAT_ARTL/VI/RJIO/A1TOPUP, ACCOUNT_TYPE = 'ASSET',
-- REPORT_GROUP = 'FLOAT') because this account exists only in service of float
-- corrections, not because it carries a real balance — it reads as $0.00 next
-- to the floats on the balance sheet, which is the honest answer: the concept
-- exists, the balance never does.
--
-- ONE SHARED ACCOUNT ACROSS ALL FOUR FLOATS, not one per operator: the account
-- always nets to zero regardless of which float the correction is for, so a
-- per-operator split would add rows without adding information. The float
-- actually being corrected is already recorded on the acc_float_movement row's
-- own ACCOUNT_CODE and on the voucher's narration.
--
-- ALLOW_MANUAL = FALSE, same reasoning as the floats themselves (A7): this
-- account is moved only by the close endpoint that owns it, never by the
-- generic journal endpoint. IS_RECONCILABLE = FALSE: nobody counts it
-- independently — it is not a physical thing to count, it is the correction's
-- own paper trail.
--
-- SORT_ORDER 940 places it immediately after FLOAT_A1TOPUP (930), as the fifth
-- and last member of the FLOAT report group.
--
-- ⚠ APPEND-ONLY from the moment this is applied anywhere. A change of mind is
-- a later migration, never an edit to this file.
-- ============================================================================

SELECT 'V38: seeding FLOAT_FACE_ADJUSTMENT...' AS Status;

-- WHERE NOT EXISTS rather than INSERT IGNORE, following V21/V34's own seeding
-- pattern: IGNORE would also swallow a genuine failure, such as a violated
-- foreign key onto ref_account_type or ref_business, and report success.
INSERT INTO acc_account (ACCOUNT_CODE, DISPLAY_NAME, ACCOUNT_TYPE, BUSINESS_CODE, REPORT_GROUP,
                         IS_RECONCILABLE, ALLOW_MANUAL, REQUIRES_PARTY, SORT_ORDER, NOTE)
SELECT src.* FROM (
  SELECT 'FLOAT_FACE_ADJUSTMENT' AS ACCOUNT_CODE, 'Float Face Adjustment' AS DISPLAY_NAME,
         'ASSET' AS ACCOUNT_TYPE, 'RECHARGE' AS BUSINESS_CODE, 'FLOAT' AS REPORT_GROUP,
         FALSE AS IS_RECONCILABLE, FALSE AS ALLOW_MANUAL, FALSE AS REQUIRES_PARTY,
         940 AS SORT_ORDER,
         'Wash account for a face-only correction (explained.reason = FACE_ADJUSTMENT, endpoint 4); always Dr/Cr itself for the same amount and nets to 0.00 (log 24/25)'
         AS NOTE
) AS src
WHERE NOT EXISTS (SELECT 1 FROM acc_account a WHERE a.ACCOUNT_CODE = 'FLOAT_FACE_ADJUSTMENT');

-- The gate V21/V34's own seeds do not get: this file exists for ONE row, so if
-- the row is not there afterwards the migration has failed whatever Flyway
-- says.
SET @ok = (
    SELECT COUNT(*) FROM acc_account
    WHERE ACCOUNT_CODE = 'FLOAT_FACE_ADJUSTMENT'
      AND ACCOUNT_TYPE = 'ASSET' AND ALLOW_MANUAL = FALSE AND IS_ACTIVE = TRUE
);
-- MESSAGE_TEXT is capped at 128 characters and MySQL hard-errors above it, per
-- V32's header.
SET @msg = IF(@ok = 1, '',
    'V38 FAILED: FLOAT_FACE_ADJUSTMENT is not an active ASSET account with ALLOW_MANUAL=FALSE');

-- The DELIMITER wrapper is V27's pattern, not decoration: without it Flyway's
-- parser ends the statement at the first semicolon inside the body.
DROP PROCEDURE IF EXISTS v38_assert;

DELIMITER $$
CREATE PROCEDURE v38_assert(IN p_failure TEXT)
BEGIN
    IF p_failure <> '' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = p_failure;
    END IF;
END$$
DELIMITER ;

CALL v38_assert(@msg);
DROP PROCEDURE v38_assert;

SELECT 'V38: complete.' AS Status;
