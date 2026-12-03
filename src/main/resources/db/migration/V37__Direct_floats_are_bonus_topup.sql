-- ============================================================================
-- V37: FLOAT_ARTL, FLOAT_VI and FLOAT_RJIO are BONUS_TOPUP, not TXN_RATE
-- ============================================================================
-- Spec: next-session-float-bonus-topup.md, out of recharge-technical-decisions.md
-- §18 (2026-11-23) and §19 (2026-11-24).
--
-- ⚠ THE REAL NEXT VERSION, CHECKED AGAINST THE DIRECTORY, NOT ASSUMED — V36 was
-- the head when this file was written.
--
-- §18/§19's finding: Airtel, Vi and Jio do not pay a per-transaction rate on top
-- of face value (V21's original FLOAT_PATTERN = 'TXN_RATE' for all four floats).
-- They pay a bonus on top-up instead — FRD §7.2.1, BONUS_TOPUP — what the
-- operator credits to the wallet is more than what the shop paid for it.
-- A1Topup alone is confirmed to stay TXN_RATE (ratio 1.0, margin from the
-- per-transaction rate). FLOAT_PATTERN = 'BOTH' was asked about and ruled out
-- for all three (§19 item 3): none of them charge a standing per-transaction
-- rate in addition to the bonus.
--
-- 'BONUS_TOPUP' is already a seeded ref_float_pattern row (V21:193) — nothing
-- has used it until now.
--
-- acc_commission_rate's existing ARTL/RJIO/VI 'DIRECT' rows (V25: 3.00%, 2.50%,
-- 2.50%) are NOT touched here and must not be zeroed — owner-confirmed, they
-- ARE the bonus-on-topup ratio (pay Rs 100, float credited Rs 103 for Airtel),
-- read by ManualVoucherService at top-up time. The application layer is what
-- now forces r = 0 in the sale-time commission formula for these three, so the
-- margin embedded at top-up is not recognised a second time at sale (design-
-- ledger.md §3.3's worked example is exactly this: WA = 0.97087379 recognises
-- the commission through the float's cost/face gap, not through r).

UPDATE acc_account
   SET FLOAT_PATTERN = 'BONUS_TOPUP'
 WHERE ACCOUNT_CODE IN ('FLOAT_ARTL', 'FLOAT_VI', 'FLOAT_RJIO');
