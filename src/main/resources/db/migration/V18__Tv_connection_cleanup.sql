-- ============================================================================
-- V18: TV connection cleanup
-- ============================================================================
-- Spec: design-domain.md §6.3 (the V18 row) and §4.6.
--
-- rc_dishtv_dtls: fix the two known bad rows, add the operator FK only once
-- both are fixed, add an advisory (never fabricated) customer link, and the
-- three read-path indexes.
-- ============================================================================

SELECT 'V18: cleaning up TV connection data...' AS Status;

-- ============================================================================
-- 1. Repoint ZINGTV — the client says Zing is out of business (design-domain.md §4.6)
-- ============================================================================
UPDATE rc_dishtv_dtls SET DISHTV_TYP = 'DISHTV' WHERE DISHTV_TYP = 'ZINGTV';

-- ============================================================================
-- 2. Widen DISHTV_TYP before the all-null row can take 'TVOPR_UNKNOWN'
-- ============================================================================
-- ⚠ ORDER IS LOAD-BEARING (V10's own correction note). DISHTV_TYP is
-- VARCHAR(10) in production; 'TVOPR_UNKNOWN' is 13 characters and would
-- truncate silently on an unguarded UPDATE, the same truncation trap V10's
-- header records for OPERATOR_CODE. Widened to VARCHAR(20) to match
-- rc_operator.OPERATOR_CODE exactly — the fk_dishtv_typ FK below requires
-- matching types.
SET @col_type = (
    SELECT COLUMN_TYPE FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_dishtv_dtls' AND COLUMN_NAME = 'DISHTV_TYP'
);
SET @sql = IF(
    @col_type <> 'varchar(20)',
    'ALTER TABLE rc_dishtv_dtls MODIFY COLUMN DISHTV_TYP VARCHAR(20) NULL',
    'SELECT ''rc_dishtv_dtls.DISHTV_TYP already varchar(20)'' AS Info'
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ============================================================================
-- 3. The one all-null row — set, never guessed (design-domain.md §4.6)
-- ============================================================================
-- DISHTV_NO='121232' has DISHTV_TYP, CONTACT_NUM and NAME all NULL. Setting
-- the type to the sentinel is what lets the operator FK become NOT
-- NULL-able; CONTACT_NUM and NAME stay NULL, because there is nothing to
-- infer them from.
UPDATE rc_dishtv_dtls SET DISHTV_TYP = 'TVOPR_UNKNOWN' WHERE DISHTV_TYP IS NULL;

-- ============================================================================
-- 4. FK DISHTV_TYP -> rc_operator, only possible after both fixes above
-- ============================================================================
-- Checked live first, same defensive pattern as V17: a value this migration
-- did not anticipate should be a readable SIGNAL, not a bare errno 1452.
SET @unresolved_typ = (
    SELECT GROUP_CONCAT(DISTINCT d.DISHTV_TYP ORDER BY d.DISHTV_TYP)
    FROM rc_dishtv_dtls d
    WHERE NOT EXISTS (SELECT 1 FROM rc_operator o WHERE o.OPERATOR_CODE = d.DISHTV_TYP)
);
DROP PROCEDURE IF EXISTS v18_assert;
DELIMITER $$
CREATE PROCEDURE v18_assert(IN p_message TEXT)
BEGIN
    IF p_message IS NOT NULL THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = p_message;
    END IF;
END$$
DELIMITER ;
CALL v18_assert(
    IF(@unresolved_typ IS NULL, NULL,
       LEFT(CONCAT('V18: rc_dishtv_dtls.DISHTV_TYP resolves to no operator for: ', @unresolved_typ), 128))
);
DROP PROCEDURE v18_assert;

SET @fk_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_dishtv_dtls'
       AND CONSTRAINT_NAME = 'fk_dishtv_typ' AND CONSTRAINT_TYPE = 'FOREIGN KEY'
);
SET @sql = IF(
    @fk_exists = 0,
    'ALTER TABLE rc_dishtv_dtls
        ADD CONSTRAINT fk_dishtv_typ FOREIGN KEY (DISHTV_TYP) REFERENCES rc_operator (OPERATOR_CODE)',
    'SELECT ''fk_dishtv_typ already exists'' AS Info'
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ============================================================================
-- 5. CUST_ID — advisory, backfilled by exact CONTACT_NUM match, never
--    fabricated (design-domain.md §4.6, requirement 8)
-- ============================================================================
SET @col_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_dishtv_dtls' AND COLUMN_NAME = 'CUST_ID'
);
SET @sql = IF(
    @col_exists = 0,
    'ALTER TABLE rc_dishtv_dtls ADD COLUMN CUST_ID INT NULL',
    'SELECT ''rc_dishtv_dtls.CUST_ID exists'' AS Info'
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- Exact match only, and only when it is unambiguous — the measured data has
-- zero ambiguous cases, but this is written to stay correct if that ever
-- changes rather than to assume it never will. The other rows (369 of 458,
-- measured 2026-10-01) stay NULL: staff still pick a CONNECTION, the
-- customer link is advisory (§4.6).
-- The WHERE clause's own count=1 check is what guarantees the scalar
-- subquery in SET is unambiguous; it runs only for rows already known to
-- have exactly one match.
UPDATE rc_dishtv_dtls d
   SET d.CUST_ID = (SELECT r.CUST_ID FROM rs_cust_dtls r WHERE r.CONTACT_NUM = d.CONTACT_NUM)
 WHERE d.CONTACT_NUM IS NOT NULL
   AND d.CUST_ID IS NULL
   AND (SELECT COUNT(*) FROM rs_cust_dtls r2 WHERE r2.CONTACT_NUM = d.CONTACT_NUM) = 1;

SET @fk_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_dishtv_dtls'
       AND CONSTRAINT_NAME = 'fk_dishtv_cust' AND CONSTRAINT_TYPE = 'FOREIGN KEY'
);
SET @sql = IF(
    @fk_exists = 0,
    'ALTER TABLE rc_dishtv_dtls
        ADD CONSTRAINT fk_dishtv_cust FOREIGN KEY (CUST_ID) REFERENCES rs_cust_dtls (CUST_ID)',
    'SELECT ''fk_dishtv_cust already exists'' AS Info'
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ============================================================================
-- 6. The three read-path indexes (design-domain.md §7.2)
-- ============================================================================
SET @idx_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_dishtv_dtls' AND INDEX_NAME = 'idx_dishtv_contact'
);
SET @sql = IF(@idx_exists = 0,
    'ALTER TABLE rc_dishtv_dtls ADD KEY idx_dishtv_contact (CONTACT_NUM)',
    'SELECT ''idx_dishtv_contact exists'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @idx_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_dishtv_dtls' AND INDEX_NAME = 'idx_dishtv_name'
);
SET @sql = IF(@idx_exists = 0,
    'ALTER TABLE rc_dishtv_dtls ADD KEY idx_dishtv_name (NAME)',
    'SELECT ''idx_dishtv_name exists'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @idx_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_dishtv_dtls' AND INDEX_NAME = 'idx_dishtv_typ'
);
SET @sql = IF(@idx_exists = 0,
    'ALTER TABLE rc_dishtv_dtls ADD KEY idx_dishtv_typ (DISHTV_TYP)',
    'SELECT ''idx_dishtv_typ exists'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SELECT 'V18: complete.' AS Status;
