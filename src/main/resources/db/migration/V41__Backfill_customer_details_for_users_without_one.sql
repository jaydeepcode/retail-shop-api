-- ============================================================================
-- V41: Backfill rs_cust_dtls for rc_user accounts missing one
-- ============================================================================
-- ⚠ THE CAP MOVES WITH THIS FILE. spring.flyway.target went 40 -> 41 in
-- application.properties and application-container.properties, owner
-- decision 2026-12-14. Recorded here rather than in a commit message alone,
-- per OWNER-GATE.md: raising the cap is a deliberate act and never a side
-- effect of adding a file.
--
-- WHY. UserController.getUserDetails() reads the logged-in operator's name
-- from rs_cust_dtls via CustomerDetailsRepository.findByUserId(id), falling
-- back to the literal "Unknown"/"User" when no row matches — which is what
-- the corner of every screen was showing. V1's own backfill (its PHASE 2)
-- only ever copied names into rs_cust_dtls for rows reachable through
-- wt_purchase_party, i.e. water-business customers — never for the rc_user
-- accounts staff log in with. rc_user.FIRST_NAME/LAST_NAME, the columns that
-- once held those names directly, were dropped by V2 before any such copy
-- ran, so there is no first-party source left in this database to recover
-- them from.
--
-- The name below is supplied by the owner in-session (2026-12-14), not
-- guessed from the "Jaydeep Traders" branding. Any other rc_user left
-- without a row gets a readable placeholder built from its own username, so
-- the corner reads a name nobody chose rather than "Unknown User" — sections
-- treat a preselected choice as worse than an honest placeholder (see
-- shop-web/CLAUDE.md "the screen suggests, it does not decide"); the same
-- spirit applies here; it is editable through the app once someone looks.
--
-- WHERE NOT EXISTS rather than INSERT IGNORE, following V21/V34/V38/V39/V40's
-- own seeding pattern: IGNORE would also swallow a genuine failure (e.g. a
-- violated FK onto rc_user) and report success.
-- ============================================================================

SELECT 'V41: backfilling rs_cust_dtls for rc_user accounts missing one...' AS Status;

-- 1. The owner's own admin account(s): the real name, confirmed in-session.
INSERT INTO rs_cust_dtls (FIRST_NAME, LAST_NAME, CONTACT_NUM, USER_ID, IS_ADMIN, STATUS_CODE, CRE_DTTM)
SELECT 'Jaydeep', 'Mangle', '0', u.id, TRUE, 'ACTIVE', NOW()
FROM rc_user u
WHERE u.ROLES LIKE '%ROLE_ADMIN%'
  AND NOT EXISTS (SELECT 1 FROM rs_cust_dtls c WHERE c.USER_ID = u.id);

-- 2. Anyone else left without a row: a placeholder from their own username,
--    not a name nobody chose.
INSERT INTO rs_cust_dtls (FIRST_NAME, LAST_NAME, CONTACT_NUM, USER_ID, IS_ADMIN, STATUS_CODE, CRE_DTTM)
SELECT CONCAT(UPPER(SUBSTRING(u.USER_NAME, 1, 1)), SUBSTRING(u.USER_NAME, 2)), '.', '0', u.id,
       (u.ROLES LIKE '%ROLE_ADMIN%'), 'ACTIVE', NOW()
FROM rc_user u
WHERE NOT EXISTS (SELECT 1 FROM rs_cust_dtls c WHERE c.USER_ID = u.id);

-- The gate: every rc_user must have exactly one rs_cust_dtls row afterwards.
SET @orphans = (
    SELECT COUNT(*) FROM rc_user u
    WHERE NOT EXISTS (SELECT 1 FROM rs_cust_dtls c WHERE c.USER_ID = u.id)
);
SET @msg = IF(@orphans = 0, '',
    'V41 FAILED: rc_user accounts still without a rs_cust_dtls row');

-- The DELIMITER wrapper is V27's/V40's pattern, not decoration: without it
-- Flyway's parser ends the statement at the first semicolon inside the body.
DROP PROCEDURE IF EXISTS v41_assert;

DELIMITER $$
CREATE PROCEDURE v41_assert(IN p_failure TEXT)
BEGIN
    IF p_failure <> '' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = p_failure;
    END IF;
END$$
DELIMITER ;

CALL v41_assert(@msg);
DROP PROCEDURE v41_assert;

SELECT 'V41: complete.' AS Status;
