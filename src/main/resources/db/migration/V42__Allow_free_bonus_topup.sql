-- ============================================================================
-- V42: ck_fbatch_pos relaxed — COST_PAID may now be 0
-- ============================================================================
-- ⚠ THE CAP MOVES WITH THIS FILE. spring.flyway.target went 41 -> 42 in
-- application.properties and application-container.properties, owner
-- decision 2026-12-14. Recorded here rather than in a commit message alone,
-- per OWNER-GATE.md: raising the cap is a deliberate act and never a side
-- effect of adding a file.
--
-- WHY. A BONUS_TOPUP float (FLOAT_ARTL/FLOAT_RJIO/FLOAT_VI, V37) can receive a
-- 100%-free top-up: the operator credits face for a sale incentive and no
-- real cash leaves any account, so costPaid = 0 is a legitimate figure to
-- record, not a missing one. V24's CONSTRAINT ck_fbatch_pos
-- CHECK (FACE_ADDED > 0 AND COST_PAID > 0) refuses the row outright —
-- found running ManualVoucherServiceBonusTopupTest's own new case, a
-- SQLException the service-level fix could not see coming, since
-- ManualVoucherService.postPurchase builds the GL legs and the
-- acc_float_batch row in the same transaction and this check fires on the
-- INSERT.
--
-- FACE_ADDED > 0 is untouched: a top-up of zero face is not a top-up at all,
-- and requirePositive(amount, "amount") already refuses that above the
-- database.
--
-- MySQL cannot ALTER a CHECK constraint's definition in place; dropping and
-- re-adding under the SAME name keeps V27's gate (which asserts existence by
-- name, not by definition) satisfied with no change there.
-- ============================================================================

SELECT 'V42: relaxing ck_fbatch_pos...' AS Status;

ALTER TABLE acc_float_batch DROP CHECK ck_fbatch_pos;
ALTER TABLE acc_float_batch ADD CONSTRAINT ck_fbatch_pos
    CHECK (FACE_ADDED > 0 AND COST_PAID >= 0);

SELECT 'V42: complete.' AS Status;
