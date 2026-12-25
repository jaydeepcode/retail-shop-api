-- ============================================================================
-- V45: rc_vendor_call_log.RECHARGE_ID becomes nullable, for BALANCE_PROBE
-- ============================================================================
-- ⚠ THE CAP MOVES WITH THIS FILE. spring.flyway.target went 44 -> 45 in
-- application.properties and application-container.properties, owner
-- decision 2026-12-24. Recorded here rather than in a commit message alone,
-- per OWNER-GATE.md: raising the cap is a deliberate act and never a side
-- effect of adding a file.
--
-- WHY. design-vendor-gateway.md §7 step 6 (the balance health probe, §5.3)
-- calls gateway.balance() on a schedule, independent of any one recharge,
-- and logs it as a BALANCE_PROBE row in rc_vendor_call_log — a call type
-- V44 already allows (ck_vcl_call_type). But V44:98 declared
-- RECHARGE_ID INT NOT NULL with an FK to rc_recharge, which made a
-- BALANCE_PROBE row impossible to insert at all: a balance check is not
-- about any one recharge, so it has nothing to put there. Found building
-- step 6, not anticipated when V44 was written.
--
-- SAFE: RECHARGE_ID stays NOT NULL for every row that already exists
-- (SUBMIT/STATUS_POLL always had one) and for every future SUBMIT/
-- STATUS_POLL row too — ck_vcl_recharge_required (added below) enforces
-- that structurally, so loosening the column does not loosen the actual
-- rule for the rows it always applied to. Only BALANCE_PROBE gets to omit
-- it, which is new data this table has never held before this migration.
-- ============================================================================

SELECT 'V45: making rc_vendor_call_log.RECHARGE_ID nullable for BALANCE_PROBE...' AS Status;

SET @is_nullable = (
    SELECT IS_NULLABLE FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_vendor_call_log'
       AND COLUMN_NAME = 'RECHARGE_ID'
);
SET @sql = IF(@is_nullable = 'NO',
    'ALTER TABLE rc_vendor_call_log MODIFY COLUMN RECHARGE_ID INT NULL',
    'SELECT ''rc_vendor_call_log.RECHARGE_ID already nullable'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @constraint_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_vendor_call_log'
       AND CONSTRAINT_NAME = 'ck_vcl_recharge_required'
);
SET @sql = IF(@constraint_exists = 0,
    'ALTER TABLE rc_vendor_call_log ADD CONSTRAINT ck_vcl_recharge_required CHECK (CALL_TYPE = ''BALANCE_PROBE'' OR RECHARGE_ID IS NOT NULL)',
    'SELECT ''ck_vcl_recharge_required already exists'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SELECT 'V45: complete.' AS Status;
