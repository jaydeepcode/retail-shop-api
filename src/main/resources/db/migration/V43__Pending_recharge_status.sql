-- ============================================================================
-- V43: PENDING recharge status
-- ============================================================================
-- ⚠ THE CAP MOVES WITH THIS FILE. spring.flyway.target went 42 -> 43 in
-- application.properties and application-container.properties, owner
-- decision 2026-12-22. Recorded here rather than in a commit message alone,
-- per OWNER-GATE.md: raising the cap is a deliberate act and never a side
-- effect of adding a file.
--
-- Spec: design-vendor-gateway.md §5.6, §7 step 1. First step of the vendor
-- gateway build: the status alone, no gateway tables yet, no behaviour change.
--
-- AWAITING_RECHARGE -> PENDING -> COMPLETED | FAILED (RechargeStatus.java),
-- mirrored here so the enum and this table cannot drift (same rule V9's
-- original six follow).
-- ============================================================================

INSERT IGNORE INTO ref_recharge_status (CODE, DESCRIPTION, IS_TERMINAL) VALUES
    ('PENDING', 'Submitted to the vendor gateway; outcome not yet known', FALSE);
