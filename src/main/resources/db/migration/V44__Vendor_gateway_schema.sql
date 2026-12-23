-- ============================================================================
-- V44: Vendor gateway schema — rc_vendor, rc_vendor_operator_map,
--      rc_vendor_call_log, and three new rc_recharge columns
-- ============================================================================
-- ⚠ THE CAP MOVES WITH THIS FILE. spring.flyway.target went 43 -> 44 in
-- application.properties and application-container.properties, owner
-- decision 2026-12-23. Recorded here rather than in a commit message alone,
-- per OWNER-GATE.md: raising the cap is a deliberate act and never a side
-- effect of adding a file.
--
-- Spec: design-vendor-gateway.md §3.1, §4.1; §7 step 2. Pure schema — no
-- RechargeGateway interface, no adapter, no endpoint yet (those are steps
-- 3-5). Additive only: three new nullable columns on rc_recharge, three new,
-- empty-until-seeded tables.
--
-- rc_vendor seeded with exactly one row, A1Topup, per §9.3's "A1Topup only"
-- decision. SUPPORTS_WEBHOOK = FALSE is deliberate, not a gap: A1Topup has a
-- webhook (§1), but this integration has nowhere to point it (§5, decided
-- 2026-12-21) — the flag describes what THIS integration uses, not what the
-- vendor offers.
--
-- rc_vendor.BASE_URL records A1Topup's published base
-- (business.a1topup.com) for documentation/admin-screen display. It is NOT
-- what A1TopupGateway (step 4) actually calls: that reads a1topup.api.base-url
-- from Spring config, profile-specific, the same way water.esp.api.url
-- already differs across local/container/rehearsal/prod
-- (application-prod.properties:32-33 is the precedent cited in §7 step 4).
-- Switching sandbox -> live is therefore a config change in both places that
-- matter — this row for what a human reads, the property for what the
-- adapter calls — never a hardcoded literal in Java. CREDENTIAL_REF is a
-- property-name reference ('a1topup.api.token'), never the raw token.
--
-- rc_vendor_operator_map seed rows deliberately NOT included in this
-- migration. §7 step 2 / next-session-vendor-gateway-backend.md asked for
-- BSNL and all five A1Topup-routed TV operators, citing §1's operator-code
-- table — but that table only confirms DTV (Dish TV) and ATV (Airtel Digital
-- TV / this shop's AIRLTV); it does not give Tata Sky, Videocon D2h or Big
-- TV's vendor codes at all, and gives BSNL two candidates (BR = BSNL-STV, BT
-- = BSNL-TOPUP) without saying which this shop's single BSNL product is. A
-- migration is append-only once applied (OWNER-GATE.md) — guessing a vendor
-- code wrong here costs a second migration to fix, for a mapping nothing
-- calls yet (step 3's fake adapter doesn't need real codes; step 4's real
-- adapter does). Flagging rather than guessing. Seeded in a follow-up
-- migration once the owner confirms the five codes against A1Topup's
-- authenticated developer docs.
-- ============================================================================

SELECT 'V44: creating vendor gateway schema...' AS Status;

-- ============================================================================
-- 1. rc_vendor — one row per vendor integration (§3.1)
-- ============================================================================
CREATE TABLE IF NOT EXISTS rc_vendor (
    VENDOR_CODE       VARCHAR(20)  NOT NULL,
    ROUTE_CODE        VARCHAR(20)  NOT NULL,
    DISPLAY_NAME      VARCHAR(45)  NOT NULL,
    BASE_URL          VARCHAR(255) NOT NULL,
    AUTH_TYPE         VARCHAR(20)  NOT NULL,
    CREDENTIAL_REF    VARCHAR(100) NOT NULL,
    SUPPORTS_WEBHOOK  BOOLEAN      NOT NULL DEFAULT FALSE,
    SUPPORTS_POLL     BOOLEAN      NOT NULL DEFAULT TRUE,
    IS_ACTIVE         BOOLEAN      NOT NULL DEFAULT TRUE,
    NOTE              VARCHAR(255) NULL,
    CRE_DTTM          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (VENDOR_CODE),
    CONSTRAINT fk_vendor_route FOREIGN KEY (ROUTE_CODE)
        REFERENCES ref_recharge_route (CODE),
    CONSTRAINT ck_vendor_auth CHECK (AUTH_TYPE IN ('TOKEN_PARAM', 'API_KEY_HEADER'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- ============================================================================
-- 2. rc_vendor_operator_map — this shop's operator code <-> the vendor's own
--    (§3.1, §3.2). Empty for now; seeded once the owner confirms the vendor
--    codes (see the note above).
-- ============================================================================
CREATE TABLE IF NOT EXISTS rc_vendor_operator_map (
    ID                   INT          NOT NULL AUTO_INCREMENT,
    VENDOR_CODE          VARCHAR(20)  NOT NULL,
    OPERATOR_CODE        VARCHAR(20)  NOT NULL,
    VENDOR_OPERATOR_CODE VARCHAR(20)  NOT NULL,
    VENDOR_CIRCLE_CODE   VARCHAR(20)  NULL,
    CRE_DTTM             TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (ID),
    UNIQUE KEY uk_vom_vendor_operator (VENDOR_CODE, OPERATOR_CODE),
    CONSTRAINT fk_vom_vendor FOREIGN KEY (VENDOR_CODE)
        REFERENCES rc_vendor (VENDOR_CODE),
    CONSTRAINT fk_vom_operator FOREIGN KEY (OPERATOR_CODE)
        REFERENCES rc_operator (OPERATOR_CODE)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- ============================================================================
-- 3. rc_vendor_call_log — every submit/poll/balance-probe attempt, raw and
--    untouched, child of rc_recharge (§4.1). BIGINT PK: this grows with every
--    poll tick, not once per recharge, the same reasoning acc_voucher's PK
--    already follows (V22).
-- ============================================================================
CREATE TABLE IF NOT EXISTS rc_vendor_call_log (
    ID             BIGINT       NOT NULL AUTO_INCREMENT,
    RECHARGE_ID    INT          NOT NULL,
    VENDOR_CODE    VARCHAR(20)  NOT NULL,
    CALL_TYPE      VARCHAR(20)  NOT NULL,
    REQUESTED_AT   DATETIME     NOT NULL,
    OUTCOME        VARCHAR(20)  NOT NULL,
    ERROR_CATEGORY VARCHAR(20)  NULL,
    RAW_RESPONSE   TEXT         NULL,
    HTTP_STATUS    INT          NULL,
    VENDOR_TXID    VARCHAR(64)  NULL,
    PRIMARY KEY (ID),
    -- Serves both the per-recharge drill-down (§11's vendor-log endpoint) and
    -- the ordering it reads in.
    KEY idx_vcl_recharge (RECHARGE_ID, REQUESTED_AT),
    CONSTRAINT fk_vcl_recharge FOREIGN KEY (RECHARGE_ID)
        REFERENCES rc_recharge (RECHARGE_ID),
    CONSTRAINT fk_vcl_vendor FOREIGN KEY (VENDOR_CODE)
        REFERENCES rc_vendor (VENDOR_CODE),
    CONSTRAINT ck_vcl_call_type CHECK (CALL_TYPE IN ('SUBMIT', 'STATUS_POLL', 'BALANCE_PROBE')),
    CONSTRAINT ck_vcl_outcome CHECK (OUTCOME IN ('SUCCESS', 'PENDING', 'FAILURE', 'VENDOR_ERROR')),
    CONSTRAINT ck_vcl_error_cat CHECK (ERROR_CATEGORY IS NULL OR ERROR_CATEGORY IN
        ('AUTH', 'IP_WHITELIST', 'NETWORK', 'VENDOR_DOWN', 'CONFIG', 'UNKNOWN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- ============================================================================
-- 4. rc_recharge's three new columns (§4.1) — cheap reads for the UI/history
--    list, not a substitute for the call log above. Additive and nullable:
--    no existing row's meaning changes.
-- ============================================================================
SET @col_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_recharge'
       AND COLUMN_NAME = 'VENDOR_STATUS'
);
SET @sql = IF(@col_exists = 0,
    'ALTER TABLE rc_recharge ADD COLUMN VENDOR_STATUS VARCHAR(45) NULL',
    'SELECT ''rc_recharge.VENDOR_STATUS exists'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @col_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_recharge'
       AND COLUMN_NAME = 'VENDOR_MESSAGE'
);
SET @sql = IF(@col_exists = 0,
    'ALTER TABLE rc_recharge ADD COLUMN VENDOR_MESSAGE VARCHAR(255) NULL',
    'SELECT ''rc_recharge.VENDOR_MESSAGE exists'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @col_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_recharge'
       AND COLUMN_NAME = 'STATUS_CHECKED_AT'
);
SET @sql = IF(@col_exists = 0,
    'ALTER TABLE rc_recharge ADD COLUMN STATUS_CHECKED_AT DATETIME NULL',
    'SELECT ''rc_recharge.STATUS_CHECKED_AT exists'' AS Info');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ============================================================================
-- 5. Seed: exactly one rc_vendor row, A1Topup (§9.3). No
--    rc_vendor_operator_map rows yet — see the note at the top of this file.
-- ============================================================================
INSERT IGNORE INTO rc_vendor
    (VENDOR_CODE, ROUTE_CODE, DISPLAY_NAME, BASE_URL, AUTH_TYPE, CREDENTIAL_REF,
     SUPPORTS_WEBHOOK, SUPPORTS_POLL, IS_ACTIVE, NOTE)
VALUES
    ('A1TOPUP_API', 'A1TOPUP', 'A1Topup', 'https://business.a1topup.com',
     'TOKEN_PARAM', 'a1topup.api.token', FALSE, TRUE, TRUE,
     'A1Topup has a webhook; this integration does not use it (no public inbound domain yet, §5). Poll-only for v1.');

SELECT 'V44: complete.' AS Status;
