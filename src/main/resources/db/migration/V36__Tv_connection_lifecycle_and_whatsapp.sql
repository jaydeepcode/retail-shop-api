-- ============================================================================
-- V36: TV connection lifecycle (retire) and WhatsApp number
-- ============================================================================
-- Spec: next-session-tv-connections.md §1 (recharge-technical-decisions.md
-- §20.4, §20.9, §20.13).
--
-- ⚠ THE REAL NEXT VERSION, CHECKED AGAINST THE DIRECTORY, NOT ASSUMED. The
-- directory's head was V35 when this file was written — the opening-balance
-- migration alone has moved five times (implementation-plan.md §0.7), so this
-- number was found by listing src/main/resources/db/migration, not by
-- trusting any document.
--
-- Four additive, nullable-or-defaulted columns on rc_dishtv_dtls, all in one
-- migration since none has a dependency on the others:
--   IS_ACTIVE      TINYINT(1) NOT NULL DEFAULT 1 — every existing row stays
--                  active; nothing here retires anything.
--   RETIRED_ON     DATE NULL             — set only by the retire endpoint.
--   RETIRED_REASON VARCHAR(255) NULL     — free text, no enum (§20.13); the
--                  owner's own call, since "expired"/"replaced"/"wrong entry"
--                  are examples staff might type, not a closed list.
--   WHATSAPP_NUM   VARCHAR(45) NULL      — same width as CONTACT_NUM, no FK,
--                  no format constraint (§20.9); the messaging integration
--                  that would consume it is a separate, not-yet-started
--                  project, so validating or normalizing it now would be
--                  speculative.
--
-- Independent of V13-V19 (§20.8) — it touches no column V18 touches.
--
-- spring.flyway.target IS raised (34 -> 36) alongside this file, in the same
-- change — see application.properties for why: RcDishtvDtls now maps all
-- four new columns unconditionally, so the EXISTING tv-connections search
-- (#3) breaks with "unknown column" on any database still capped below V36.
-- That is a deliberate, recorded decision (local-dev/OWNER-GATE.md), not a
-- silent side effect of adding this file — the same norm V30 and V34 already
-- followed ("raise it with each new migration").
--
-- SAFE ALONGSIDE THE LEGACY WRITER: four additive columns, one with a
-- default that preserves every existing row's meaning (active, not
-- retired). No existing row's CUST_ID, DISHTV_TYP, CONTACT_NUM or NAME is
-- touched.
-- ============================================================================

SELECT 'V36: adding TV connection lifecycle and WhatsApp columns...' AS Status;

SET @col_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_dishtv_dtls'
       AND COLUMN_NAME = 'IS_ACTIVE'
);
SET @sql = IF(@col_exists = 0,
    'ALTER TABLE rc_dishtv_dtls ADD COLUMN IS_ACTIVE TINYINT(1) NOT NULL DEFAULT 1',
    'SELECT ''rc_dishtv_dtls.IS_ACTIVE exists'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @col_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_dishtv_dtls'
       AND COLUMN_NAME = 'RETIRED_ON'
);
SET @sql = IF(@col_exists = 0,
    'ALTER TABLE rc_dishtv_dtls ADD COLUMN RETIRED_ON DATE NULL',
    'SELECT ''rc_dishtv_dtls.RETIRED_ON exists'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @col_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_dishtv_dtls'
       AND COLUMN_NAME = 'RETIRED_REASON'
);
SET @sql = IF(@col_exists = 0,
    'ALTER TABLE rc_dishtv_dtls ADD COLUMN RETIRED_REASON VARCHAR(255) NULL',
    'SELECT ''rc_dishtv_dtls.RETIRED_REASON exists'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @col_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_dishtv_dtls'
       AND COLUMN_NAME = 'WHATSAPP_NUM'
);
SET @sql = IF(@col_exists = 0,
    'ALTER TABLE rc_dishtv_dtls ADD COLUMN WHATSAPP_NUM VARCHAR(45) NULL',
    'SELECT ''rc_dishtv_dtls.WHATSAPP_NUM exists'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SELECT 'V36: complete.' AS Status;
