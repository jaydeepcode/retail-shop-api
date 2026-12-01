-- ============================================================================
-- V17: Credit request extensions — what V28 left behind
-- ============================================================================
-- Spec: design-domain.md §6.3 (the V17 row), §4.5, §6.4, §7.2;
-- db/migration/README.md's "What V17 keeps when cutover writes it".
--
-- ⚠ THIS FILE IS MUCH SMALLER THAN design-domain.md §6.3 DESCRIBES. V28
-- already added rc_credit_req's CRE_BY/NOTE/TXN_ID columns, dropped
-- CRED_DTTM_UNIQUE and added idx_credit_cust_dttm — S3 needed that index
-- before S6 could reach this file at all (out-of-order=false; see
-- README.md's own account). What is left is exactly the two things README.md
-- names, plus the one index design-domain.md §7.2 lists for V17 that V28's
-- narrower scope did not happen to include:
--
--   1. The two placeholder rs_cust_dtls rows (CUST_ID 191, 311) and the FK
--      CUST_ID -> rs_cust_dtls they enable — writing to the book of record,
--      which only S6 is allowed to do.
--   2. FK req_type -> ref_credit_req_type — unverified against the live
--      column until now, so checked defensively rather than left to fail
--      with a bare errno 1452 mid-migration.
--   3. idx_credit_dttm (CRED_DTTM alone) — serves a pure date-range scan
--      that idx_credit_cust_dttm (CUST_ID, CRED_DTTM) cannot cover, since a
--      query that does not filter on CUST_ID cannot use CUST_ID-leading
--      index as its leftmost prefix.
--
-- Every ALTER below is guarded the way V28 guards its own, per README.md's
-- explicit instruction: this file must not assume a database that has not
-- already had V28.
-- ============================================================================

SELECT 'V17: extending the credit request table...' AS Status;

-- ============================================================================
-- 1. The two placeholder rs_cust_dtls rows (design-domain.md §4.5, §8.13)
-- ============================================================================
-- Both net exactly ₹0.00, so they never surface in the credit book. Inserted
-- with explicit CUST_ID values into an AUTO_INCREMENT column, which MySQL
-- permits and simply advances the counter past them.
--
-- ⚠ CRE_DTTM IS SUPPLIED EXPLICITLY, NOT LEFT TO A DEFAULT — THERE ISN'T ONE.
-- Found rehearsing this migration against a true from-scratch run on
-- production's own dump: `db/legacy-baseline.sql`'s reconstruction of this
-- table (same "a reconstruction" caveat V8's own checksum mismatch already
-- carries) gives CRE_DTTM `DEFAULT CURRENT_TIMESTAMP`, which is why this
-- INSERT never failed in CutoverMigrationTest or against the developer
-- restore — on the restore, CUST_ID 191/311 already existed from an earlier
-- run, so the WHERE NOT EXISTS guard made the INSERT a silent no-op every
-- time, masking it completely. The real column is `NOT NULL` with no
-- default at all (`DESCRIBE rs_cust_dtls` against the real dump). NOW()
-- stands in for "whenever this migration runs," the same reasoning CURDATE()
-- gets in V16/V20 for RETIRED_ON — these are placeholder rows with no real
-- creation moment to record.
INSERT INTO rs_cust_dtls (CUST_ID, FIRST_NAME, LAST_NAME, CONTACT_NUM, STATUS_CODE, CRE_DTTM)
SELECT 191, 'Deleted', 'customer 191', '0', 'INACTIVE', NOW() FROM (SELECT 1) d
WHERE NOT EXISTS (SELECT 1 FROM rs_cust_dtls WHERE CUST_ID = 191);

INSERT INTO rs_cust_dtls (CUST_ID, FIRST_NAME, LAST_NAME, CONTACT_NUM, STATUS_CODE, CRE_DTTM)
SELECT 311, 'Deleted', 'customer 311', '0', 'INACTIVE', NOW() FROM (SELECT 1) d
WHERE NOT EXISTS (SELECT 1 FROM rs_cust_dtls WHERE CUST_ID = 311);

-- ============================================================================
-- 2. FK rc_credit_req.CUST_ID -> rs_cust_dtls, now that 191/311 exist
-- ============================================================================
-- Checked defensively first: if any CUST_ID besides the two orphans this
-- file just inserted still resolves to nothing, that is new, unrecorded
-- data corruption, not the documented 191/311 — surfaced as a readable
-- message rather than a bare errno 1452 on the ALTER.
SET @unresolved_cust = (
    SELECT GROUP_CONCAT(DISTINCT c.CUST_ID ORDER BY c.CUST_ID)
    FROM rc_credit_req c
    WHERE NOT EXISTS (SELECT 1 FROM rs_cust_dtls r WHERE r.CUST_ID = c.CUST_ID)
);
DROP PROCEDURE IF EXISTS v17_assert;
DELIMITER $$
CREATE PROCEDURE v17_assert(IN p_message TEXT)
BEGIN
    IF p_message IS NOT NULL THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = p_message;
    END IF;
END$$
DELIMITER ;
CALL v17_assert(
    IF(@unresolved_cust IS NULL, NULL,
       LEFT(CONCAT('V17: rc_credit_req.CUST_ID resolves to nothing for: ', @unresolved_cust), 128))
);
DROP PROCEDURE v17_assert;

SET @fk_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_credit_req'
       AND CONSTRAINT_NAME = 'fk_credit_cust' AND CONSTRAINT_TYPE = 'FOREIGN KEY'
);
SET @sql = IF(
    @fk_exists = 0,
    'ALTER TABLE rc_credit_req
        ADD CONSTRAINT fk_credit_cust FOREIGN KEY (CUST_ID) REFERENCES rs_cust_dtls (CUST_ID)',
    'SELECT ''fk_credit_cust already exists'' AS Info'
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ============================================================================
-- 3. FK req_type -> ref_credit_req_type (design-domain.md §4.5, §8.7)
-- ============================================================================
-- design-domain.md keeps req_type "exactly as the legacy column uses them:
-- DBT ... DPAM". Checked live rather than assumed, per README.md's own
-- caution: "the constraint needs every one of the 4,301 existing req_type
-- values to already be a seeded code, and that has only been verified
-- against the brief, not the live column."
SET @unresolved_req_type = (
    SELECT GROUP_CONCAT(DISTINCT c.req_type ORDER BY c.req_type)
    FROM rc_credit_req c
    WHERE NOT EXISTS (SELECT 1 FROM ref_credit_req_type t WHERE t.CODE = c.req_type)
);
DROP PROCEDURE IF EXISTS v17_assert2;
DELIMITER $$
CREATE PROCEDURE v17_assert2(IN p_message TEXT)
BEGIN
    IF p_message IS NOT NULL THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = p_message;
    END IF;
END$$
DELIMITER ;
CALL v17_assert2(
    IF(@unresolved_req_type IS NULL, NULL,
       LEFT(CONCAT('V17: rc_credit_req.req_type has unseeded values: ', @unresolved_req_type), 128))
);
DROP PROCEDURE v17_assert2;

SET @fk_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_credit_req'
       AND CONSTRAINT_NAME = 'fk_credit_reqtype' AND CONSTRAINT_TYPE = 'FOREIGN KEY'
);
SET @sql = IF(
    @fk_exists = 0,
    'ALTER TABLE rc_credit_req
        ADD CONSTRAINT fk_credit_reqtype FOREIGN KEY (req_type) REFERENCES ref_credit_req_type (CODE)',
    'SELECT ''fk_credit_reqtype already exists'' AS Info'
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ============================================================================
-- 4. idx_credit_dttm — the one index V28's narrower scope left out (§7.2)
-- ============================================================================
-- Replaces the dropped CRED_DTTM_UNIQUE for a pure date-range scan.
-- idx_credit_cust_dttm (CUST_ID, CRED_DTTM), which V28 added, cannot serve
-- that: a query that does not lead with CUST_ID cannot use it as a
-- leftmost-prefix index.
SET @idx_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_credit_req' AND INDEX_NAME = 'idx_credit_dttm'
);
SET @sql = IF(
    @idx_exists = 0,
    'ALTER TABLE rc_credit_req ADD KEY idx_credit_dttm (CRED_DTTM)',
    'SELECT ''idx_credit_dttm already exists'' AS Info'
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SELECT 'V17: complete.' AS Status;
