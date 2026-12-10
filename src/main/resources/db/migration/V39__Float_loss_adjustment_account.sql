-- ============================================================================
-- V39: LOSS_FLOAT_ADJUSTMENT — the real-balance expense account a
--      FACE_ADJUSTMENT write-down posts against
-- ============================================================================
-- ⚠ THE CAP MOVES WITH THIS FILE. spring.flyway.target went 38 -> 39 in
-- application.properties and application-container.properties, owner decision
-- 2026-12-09 (recharge-technical-decisions.md §26,
-- next-session-float-wa-negative-commission.md). Recorded here rather than in
-- a commit message alone, per OWNER-GATE.md: raising the cap is a deliberate
-- act and never a side effect of adding a file.
--
-- WHAT THIS SESSION BUILDS. §26 found that V38's FACE_ADJUSTMENT, by always
-- posting COST_DELTA = 0, can push a bonus float's weighted-average cost ratio
-- (WA = SUM(COST_DELTA)/SUM(FACE_DELTA)) above 1.0 — the mirror image of the
-- dilution failure §25 item 4 already rejected on the ADD direction, just
-- never checked on the OUT direction it actually built. Once WA crosses 1.0,
-- RechargeLedgerPostings.postCompletion's commission() goes negative and its
-- `signum() > 0` guard silently drops that leg, so the next sale on that float
-- posts an unbalanced voucher and fails outright — reproduced live on 3306,
-- FLOAT_ARTL, "DR 100.00 vs CR 100.23".
--
-- WHY A NEW ACCOUNT, NOT EXP_RCHG_LOSS. EXP_RCHG_LOSS (V21, design-ledger.md
-- §7.3) already exists and is EXPENSE/RECHARGE/ALLOW_MANUAL=TRUE, so reusing
-- it would need no migration. Rejected: it is seeded against one specific
-- case — a refund of a COMPLETED recharge — confirmed unreachable in the state
-- machine and documented to stay at zero. Posting a real, expected-to-recur
-- write-down into it would make that account's nonzero balance ambiguous
-- between "the unreachable case happened" and "a float adjustment drifted",
-- the same mistake V34's INC_CASH_OVER reasoning already rejected on the
-- income side ("degrades rather than breaks, which is the worse failure").
--
-- WHY THIS ACCOUNT CARRIES A REAL BALANCE, UNLIKE V38's WASH ACCOUNT.
-- FLOAT_FACE_ADJUSTMENT (V38) nets to 0.00 by construction because a pure
-- face-side correction was decided to never touch real cost. This account is
-- the opposite case: LedgerCloseService.postFaceAdjustment posts here only
-- when the correction would otherwise leave WA > 1.0, and the amount posted
-- (ledger - newFace) is a real loss the bad original top-up entry was always
-- hiding — it is meant to carry a real, nonzero, P&L-visible balance.
--
-- EXPENSE / RECHARGE / REPORT_GROUP EXPENSE, matching EXP_BANK_CHARGES and
-- EXP_RCHG_LOSS's own convention: expense accounts group under REPORT_GROUP
-- 'EXPENSE', with BUSINESS_CODE carrying the RECHARGE scoping, never the
-- report group itself.
--
-- ALLOW_MANUAL = FALSE: posted only by LedgerCloseService's FACE_ADJUSTMENT
-- path, never the generic journal endpoint — same reasoning as
-- FLOAT_FACE_ADJUSTMENT (V38) and the floats themselves (A7).
-- IS_RECONCILABLE = FALSE: nobody counts an expense account independently.
--
-- SORT_ORDER 635 sits between EXP_RCHG_LOSS (630) and EXP_SUNDRY_SHOP (640):
-- adjacent to the other recharge-scoped loss account, inside the expense
-- block V21 already laid out.
--
-- ⚠ APPEND-ONLY from the moment this is applied anywhere. A change of mind is
-- a later migration, never an edit to this file.
-- ============================================================================

SELECT 'V39: seeding LOSS_FLOAT_ADJUSTMENT...' AS Status;

-- WHERE NOT EXISTS rather than INSERT IGNORE, following V21/V34/V38's own
-- seeding pattern: IGNORE would also swallow a genuine failure, such as a
-- violated foreign key onto ref_account_type or ref_business, and report
-- success.
INSERT INTO acc_account (ACCOUNT_CODE, DISPLAY_NAME, ACCOUNT_TYPE, BUSINESS_CODE, REPORT_GROUP,
                         IS_RECONCILABLE, ALLOW_MANUAL, REQUIRES_PARTY, SORT_ORDER, NOTE)
SELECT src.* FROM (
  SELECT 'LOSS_FLOAT_ADJUSTMENT' AS ACCOUNT_CODE, 'Loss on Float Adjustment' AS DISPLAY_NAME,
         'EXPENSE' AS ACCOUNT_TYPE, 'RECHARGE' AS BUSINESS_CODE, 'EXPENSE' AS REPORT_GROUP,
         FALSE AS IS_RECONCILABLE, FALSE AS ALLOW_MANUAL, FALSE AS REQUIRES_PARTY,
         635 AS SORT_ORDER,
         'Write-down posted by a FACE_ADJUSTMENT (endpoint 4) when the correction would otherwise '
         'leave a float''s weighted-average cost ratio above 1.0 (log 26)'
         AS NOTE
) AS src
WHERE NOT EXISTS (SELECT 1 FROM acc_account a WHERE a.ACCOUNT_CODE = 'LOSS_FLOAT_ADJUSTMENT');

-- The gate V21/V34/V38's own seeds do not get: this file exists for ONE row,
-- so if the row is not there afterwards the migration has failed whatever
-- Flyway says.
SET @ok = (
    SELECT COUNT(*) FROM acc_account
    WHERE ACCOUNT_CODE = 'LOSS_FLOAT_ADJUSTMENT'
      AND ACCOUNT_TYPE = 'EXPENSE' AND ALLOW_MANUAL = FALSE AND IS_ACTIVE = TRUE
);
-- MESSAGE_TEXT is capped at 128 characters and MySQL hard-errors above it, per
-- V32's header.
SET @msg = IF(@ok = 1, '',
    'V39 FAILED: LOSS_FLOAT_ADJUSTMENT is not an active EXPENSE account with ALLOW_MANUAL=FALSE');

-- The DELIMITER wrapper is V27's pattern, not decoration: without it Flyway's
-- parser ends the statement at the first semicolon inside the body.
DROP PROCEDURE IF EXISTS v39_assert;

DELIMITER $$
CREATE PROCEDURE v39_assert(IN p_failure TEXT)
BEGIN
    IF p_failure <> '' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = p_failure;
    END IF;
END$$
DELIMITER ;

CALL v39_assert(@msg);
DROP PROCEDURE v39_assert;

SELECT 'V39: complete.' AS Status;
