-- ============================================================================
-- V15: Recharge backfill
-- ============================================================================
-- Spec: design-domain.md §6.3 (the V15 row) and §3.2's seed-mapping table,
-- log §8.5 (the SRVTE*/FY-boundary correction) and §15.8 (the VI merge's
-- date split).
--
-- One rc_recharge row per historical rc_txn_details row with
-- txn_flg IN ('MOBL','TV') — the aggregate root V12 created, empty, until
-- now.
--
-- ⚠ THE COEXISTENCE GUARD, SAME REASONING AS V13's. The new counter
-- (RechargeSettlementService) writes txn_flg IN ('MOBL','TV') item lines for
-- every live sale too, each with its own rc_recharge row already inserted in
-- the same transaction. This backfill must never try to insert a second
-- rc_recharge row for a (TXN_ID, SEQ_NO) the new counter already has one
-- for — "has no rc_recharge row yet" is what "history" means here, exactly
-- as "has no rc_txn_payment row yet" was V13's definition.
--
-- ⚠ THE DATE BOUNDARY IS 2026-04-01 FOR TWO DIFFERENT REASONS THAT HAPPEN TO
-- COINCIDE (design-domain.md §3.2's caveat). The ROUTE boundary is a
-- historical fact: Saravate's codes started standing in for A1Topup on that
-- date (log §8.5). The OPERATOR boundary (IDEA/VDFN -> VI) is "whatever the
-- front end displays must be consistent" — the current financial year at
-- go-live. Both use fy.start.month's April convention, kept as one literal
-- date rather than two, per the design's own recommendation: "every FY the
-- front end could show is then internally consistent."
-- ============================================================================

SELECT 'V15: backfilling rc_recharge from history...' AS Status;

-- ⚠ Exactly 1 historical recharge line has amount <= 0 (design-domain.md
-- §4.4) and ck_rech_amount CHECK (AMOUNT > 0) would reject it outright.
-- Excluded and logged here rather than silently dropped — a visible row in
-- the migration's own output, not a guess at what it should have been.
SELECT 'V15: excluding and logging rows with amount <= 0 (not backfilled)' AS Status;
SELECT d.TXN_ID, d.SEQ_NO, d.txn_flg, d.amount, d.ref_company
  FROM rc_txn_details d
 WHERE d.txn_flg IN ('MOBL', 'TV')
   AND d.amount <= 0;

INSERT INTO rc_recharge
    (RECHARGE_KIND, OPERATOR_CODE, ROUTE_CODE, TARGET_NUMBER, DISHTV_NO,
     AMOUNT, RECHARGE_DTTM, STATUS_CODE, TXN_ID, SEQ_NO, CRE_BY)
SELECT
    x.RECHARGE_KIND, x.OPERATOR_CODE, x.ROUTE_CODE, x.TARGET_NUMBER, x.DISHTV_NO,
    x.AMOUNT, x.RECHARGE_DTTM, 'COMPLETED', x.TXN_ID, x.SEQ_NO, NULL
FROM (
    SELECT
        d.TXN_ID,
        d.SEQ_NO,
        d.amount AS AMOUNT,
        h.TXN_DTTM AS RECHARGE_DTTM,
        CASE d.txn_flg WHEN 'MOBL' THEN 'MOBILE' WHEN 'TV' THEN 'TV' END AS RECHARGE_KIND,
        TRIM(d.reference_no) AS TARGET_NUMBER,
        -- DISHTV_NO set only for TV lines whose trimmed number resolves
        -- against the connection table — advisory, never fabricated
        -- (design-domain.md §4.6, R3: 4,152 of 9,436 TV rows resolve).
        CASE WHEN d.txn_flg = 'TV'
                  AND EXISTS (SELECT 1 FROM rc_dishtv_dtls dt WHERE dt.DISHTV_NO = TRIM(d.reference_no))
             THEN TRIM(d.reference_no)
             ELSE NULL
        END AS DISHTV_NO,
        -- The §3.2 seed mapping, applied to NULLIF(TRIM(ref_company), '') so
        -- a blank and a NULL resolve the same way.
        CASE
            WHEN NULLIF(TRIM(d.ref_company), '') IS NULL THEN
                IF(d.txn_flg = 'MOBL', 'MOBL_UNKNOWN', 'TVOPR_UNKNOWN')
            WHEN TRIM(d.ref_company) IN ('ARTL', 'BSNL', 'RJIO') THEN TRIM(d.ref_company)
            WHEN TRIM(d.ref_company) IN ('DISHTV', 'TATASKY', 'VIDCTV', 'AIRLTV', 'BIGTV') THEN TRIM(d.ref_company)
            WHEN TRIM(d.ref_company) = 'RNRL' THEN 'RNRL'
            WHEN TRIM(d.ref_company) IN ('IDEA', 'VDFN') THEN
                IF(h.TXN_DTTM >= '2026-04-01', 'VI', TRIM(d.ref_company))
            WHEN TRIM(d.ref_company) IN ('SRVTEI', 'SRVTEV') THEN
                IF(h.TXN_DTTM >= '2026-04-01', 'VI',
                   IF(TRIM(d.ref_company) = 'SRVTEI', 'IDEA', 'VDFN'))
            WHEN TRIM(d.ref_company) = 'SRVTEA' THEN 'ARTL'
            WHEN TRIM(d.ref_company) = 'SRVTEB' THEN 'BSNL'
            WHEN TRIM(d.ref_company) = 'SRVTEJ' THEN 'RJIO'
            WHEN TRIM(d.ref_company) = 'SRVTED' THEN 'DISHTV'
            WHEN TRIM(d.ref_company) = 'SRVTE' THEN
                IF(d.txn_flg = 'MOBL', 'MOBL_UNKNOWN', 'TVOPR_UNKNOWN')
            -- Anything else unanticipated: the UNKNOWN sentinel for its kind,
            -- rather than a NOT NULL violation or a guess. V16's assertion
            -- (4) counts the real total live, so this cannot hide silently.
            ELSE IF(d.txn_flg = 'MOBL', 'MOBL_UNKNOWN', 'TVOPR_UNKNOWN')
        END AS OPERATOR_CODE,
        -- The route half of the same mapping. SRVTE* (including the bare
        -- 'SRVTE' sentinel case) is A1TOPUP from 2026-04-01, SARAVATE
        -- before; everything else is DIRECT (log §8.5).
        CASE
            WHEN TRIM(d.ref_company) IN ('SRVTEA', 'SRVTEB', 'SRVTEJ', 'SRVTED',
                                          'SRVTEI', 'SRVTEV', 'SRVTE') THEN
                IF(h.TXN_DTTM >= '2026-04-01', 'A1TOPUP', 'SARAVATE')
            ELSE 'DIRECT'
        END AS ROUTE_CODE
    FROM rc_txn_details d
    JOIN rc_txn_header h ON h.TXN_ID = d.TXN_ID
    WHERE d.txn_flg IN ('MOBL', 'TV')
      AND d.amount > 0
      -- The coexistence guard (see the file header).
      AND NOT EXISTS (
          SELECT 1 FROM rc_recharge r WHERE r.TXN_ID = d.TXN_ID AND r.SEQ_NO = d.SEQ_NO
      )
) x;

SELECT 'V15: complete.' AS Status;
