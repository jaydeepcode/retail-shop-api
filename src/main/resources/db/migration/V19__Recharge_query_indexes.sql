-- ============================================================================
-- V19: Recharge query indexes
-- ============================================================================
-- Spec: design-domain.md §6.3 (the V19 row) and §7.2.
--
-- The remaining read-path indexes on rc_recharge, split out so they can be
-- tuned or reverted without touching data — the last file in the reserved
-- V13-V19 cutover block.
-- ============================================================================

SELECT 'V19: adding the remaining recharge query indexes...' AS Status;

-- Operator/route filter and the day-summary GROUP BY.
SET @idx_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_recharge' AND INDEX_NAME = 'idx_rech_oper_route_dttm'
);
SET @sql = IF(@idx_exists = 0,
    'ALTER TABLE rc_recharge ADD KEY idx_rech_oper_route_dttm (OPERATOR_CODE, ROUTE_CODE, RECHARGE_DTTM)',
    'SELECT ''idx_rech_oper_route_dttm exists'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- The history screen's staff filter.
SET @idx_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_recharge' AND INDEX_NAME = 'idx_rech_creby_dttm'
);
SET @sql = IF(@idx_exists = 0,
    'ALTER TABLE rc_recharge ADD KEY idx_rech_creby_dttm (CRE_BY, RECHARGE_DTTM)',
    'SELECT ''idx_rech_creby_dttm exists'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- Reference search; v2's webhook lookup by vendor transaction id.
SET @idx_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_recharge' AND INDEX_NAME = 'idx_rech_extref'
);
SET @sql = IF(@idx_exists = 0,
    'ALTER TABLE rc_recharge ADD KEY idx_rech_extref (EXTERNAL_REF)',
    'SELECT ''idx_rech_extref exists'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SELECT 'V19: complete.' AS Status;
