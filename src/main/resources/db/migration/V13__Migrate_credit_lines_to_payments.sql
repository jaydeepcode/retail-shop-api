-- ============================================================================
-- V13: Migrate credit lines to payments — THE DANGEROUS ONE
-- ============================================================================
-- Spec: design-domain.md §6.3 (the V13 row), §9.4/§13.1/§13.3 of
-- recharge-technical-decisions.md, db/migration/README.md's "What V13 must
-- now do" note.
--
-- ⚠ S6 IS THE ONLY SLICE THAT TOUCHES HISTORICAL DATA (implementation-plan.md
-- §1.2). This file mutates and deletes rows in the book of record. Its only
-- rollback is the P0.4 mysqldump and the two *_bkp tables this file writes
-- itself. MUST NOT RUN without a fresh dump, the owner present, and the
-- legacy app already stopped — next-session-s6.md step 0's circuit breaker.
--
-- WHAT THIS MOVES, AND WHY (design-domain.md §6.3 "why the CRDT rows are
-- moved"). rc_txn_details carries 2,844 CRDT rows — negative amounts that
-- cancel the header's total rather than composing it, with the non-cash
-- payment method ambiguous (credit vs UPI) without manual cross-referencing.
-- Moving them into rc_txn_payment (V12) makes SUM(amount) = txn_total_amt a
-- real, assertable invariant for every header, and recovers the one thing
-- the legacy app's own tables can never show: which of them were UPI
-- (log §9.4 — 1,016 headers, ₹373,436, the only recoverable record).
--
-- ⚠ THE COEXISTENCE GUARD, AND WHY IT EXISTS. By the time this migration
-- actually runs, the new write paths (RechargeSettlementService since S3,
-- WaterTransactionService since the S6 prep commit) may already have written
-- live rows into rc_txn_payment against this same database — log §17 records
-- that the counter's live parallel run was waived for S3 but explicitly left
-- open for "before D, alongside S6". Neither new write path EVER writes
-- txn_flg='CRDT' into rc_txn_details (credit tenders go straight into
-- rc_txn_payment), so step (a)'s backup is naturally scoped to legacy-only
-- rows. But the CASH-line and CRDT/UPI-line INSERTs below are NOT naturally
-- scoped that way on their own — a header already carrying its own
-- rc_txn_payment rows from a live new-style sale must never be touched again.
-- "Has no row in rc_txn_payment yet" is therefore the operational definition
-- of "history" this migration uses, and every insert below is guarded by it.
--
-- WHAT V13 MUST SET THAT THE ORIGINAL DESIGN DID NOT NAME (README.md): every
-- row this migration inserts into rc_txn_payment sets
-- CRE_DTTM = h.TXN_DTTM, never the migration's own run date. V12's DEFAULT
-- CURRENT_TIMESTAMP would otherwise file all 2,850 migrated baskets into
-- cutover day's own tender mix (RcTxnPaymentRepository.tenderMixOn dates by
-- CRE_DTTM, not TXN_DTTM, precisely so a same-basket retry on a later day
-- does not misdate the day summary — see that repository's own comment).
--
-- IDEMPOTENT THROUGHOUT, following the repo's own idiom, because MySQL DDL
-- and DML here are not wrapped in one transaction — a mid-file failure must
-- be safely re-runnable after a fix, not just safely abortable.
-- ============================================================================

SELECT 'V13: migrating credit lines to payments...' AS Status;

-- ============================================================================
-- (a0) Snapshot the legacy-defect baseline (log §13.1)
-- ============================================================================
-- Computed LIVE against whatever the legacy app has written by now, never
-- hardcoded to a document's counts — the legacy app keeps writing until this
-- exact moment (log §13.1: "a hardcoded list of today's 25 TXN_IDs would be
-- wrong"). V14 and V16 pass when a violation is inside this snapshot and fail
-- on anything outside it: a pre-existing legacy defect must not block
-- deployment, but a defect THIS migration introduces must.
CREATE TABLE IF NOT EXISTS rc_migration_defect_baseline (
    CHECK_CODE VARCHAR(30) NOT NULL,
    TXN_ID     MEDIUMINT   NOT NULL,
    CRE_DTTM   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (CHECK_CODE, TXN_ID)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- Populate once only. A retry after a partial failure must not re-snapshot
-- against an already-mutated state — by then (d) may have zeroed the very
-- amt_returned values TENDER_IDENTITY and UNPAIRABLE_NONCASH need to read,
-- and the picture would be wrong rather than merely late.
SET @already_snapshotted = (SELECT COUNT(*) FROM rc_migration_defect_baseline);

-- DETAIL_SUM: "headers whose item lines do not sum to txn_total_amt"
-- (design-domain.md §6.3's V13 row, verbatim) — the 7 orphan headers
-- (₹1,372) recharge-technical-decisions.md §4 measured on 2026-10-01, plus
-- whatever the legacy app has added since.
INSERT INTO rc_migration_defect_baseline (CHECK_CODE, TXN_ID)
SELECT 'DETAIL_SUM', h.TXN_ID
FROM rc_txn_header h
WHERE @already_snapshotted = 0
  AND COALESCE((SELECT SUM(d.amount) FROM rc_txn_details d
                 WHERE d.TXN_ID = h.TXN_ID), 0) <> h.txn_total_amt;

-- TENDER_IDENTITY: amt_tndred - amt_returned <> txn_total_amt on the RAW,
-- pre-migration columns. A DIFFERENT and DISJOINT set from the 2,850
-- negative-amt_returned headers (c)/(d) handle below — §9.4 measured that for
-- all 2,850 of those, amt_tndred + (-amt_returned) = txn_total_amt holds with
-- ZERO exceptions, so none of them land here. What lands here is the 18
-- genuinely broken headers (₹6,412) §4 records, independent of the
-- negative-amt_returned convention entirely.
INSERT INTO rc_migration_defect_baseline (CHECK_CODE, TXN_ID)
SELECT 'TENDER_IDENTITY', h.TXN_ID
FROM rc_txn_header h
WHERE @already_snapshotted = 0
  AND h.amt_tndred - h.amt_returned <> h.txn_total_amt;

-- UNPAIRABLE_NONCASH: the non-cash portion of a negative-amt_returned header
-- that pairs with no rc_credit_req DBT row on timestamp (±2s) and amount
-- (design-domain.md §6.3's V13(c), log §9.4/§10.9). "Flag, never guess" — the
-- 4 headers (₹1,712) get no CRDT/UPI line at all in (c) below; this is what
-- lets V14 tolerate the resulting payment-sum shortfall as a recorded defect
-- rather than a migration bug.
INSERT INTO rc_migration_defect_baseline (CHECK_CODE, TXN_ID)
SELECT 'UNPAIRABLE_NONCASH', h.TXN_ID
FROM rc_txn_header h
WHERE @already_snapshotted = 0
  AND h.amt_returned < 0
  AND NOT EXISTS (
      SELECT 1 FROM rc_credit_req cr
       WHERE cr.req_type = 'DBT'
         AND cr.req_amt = h.amt_returned
         AND cr.CRED_DTTM BETWEEN h.TXN_DTTM - INTERVAL 2 SECOND
                               AND h.TXN_DTTM + INTERVAL 2 SECOND
  );

-- NEGATIVE_TOTAL: txn_total_amt < 0 — a one-off legacy reversal/correction
-- header (found rehearsing this migration against a copy of the real
-- restore: one of 73,474). ck_txnpay_amount CHECK (AMOUNT > 0) (V12) means
-- no positive-magnitude tender line can ever represent it, so (b) below
-- never inserts one for it — same "flag, never guess" treatment as
-- UNPAIRABLE_NONCASH just above, and V14's PAYMENT_SUM check tolerates
-- exactly this baseline code for exactly this reason.
INSERT INTO rc_migration_defect_baseline (CHECK_CODE, TXN_ID)
SELECT 'NEGATIVE_TOTAL', h.TXN_ID
FROM rc_txn_header h
WHERE @already_snapshotted = 0
  AND h.txn_total_amt < 0;

-- ============================================================================
-- (a) Pre-image backups (design-domain.md §6.3's V13(a))
-- ============================================================================
-- CREATE TABLE IF NOT EXISTS ... AS SELECT is idempotent for free: a re-run
-- after the backup already exists is a no-op, leaving the original pre-image
-- untouched rather than re-capturing a since-mutated one.
CREATE TABLE IF NOT EXISTS rc_txn_details_crdt_bkp AS
SELECT * FROM rc_txn_details WHERE txn_flg = 'CRDT';

CREATE TABLE IF NOT EXISTS rc_txn_header_tender_bkp AS
SELECT TXN_ID, amt_tndred, amt_returned FROM rc_txn_header;

-- ============================================================================
-- (b) + (c) combined: insert the CASH line and the derived CRDT/UPI line
-- ============================================================================
-- Combined into one INSERT, rather than "insert everything as CRDT, then
-- UPDATE some to UPI" as a literal reading of the design's (b) then (c) might
-- suggest, because that two-step reading leaves SEQ_NO assignment
-- underspecified: rc_txn_payment's SEQ_NO is a LOCAL per-basket counter
-- (RechargeSettlementService assigns it 1, 2, … per settle), not the GLOBAL
-- auto-increment rc_txn_details.SEQ_NO the legacy CRDT row happens to carry.
-- Deriving both lines together and numbering them with ROW_NUMBER() per
-- TXN_ID is what makes that local numbering correct without assuming "at
-- most one CRDT row per header" has no exceptions.
--
-- The CRDT/UPI line's payment method follows log §9.4's corrected derivation:
-- pair the non-cash portion (-amt_returned) to its rc_credit_req DBT row on
-- timestamp (±2s) and amount. A bank pseudo-customer (269/323/409) gives UPI,
-- a real customer gives CRDT. The UNPAIRABLE_NONCASH headers snapshotted
-- above get NEITHER — excluded here, never guessed.
--
-- ⚠ CRE_REQ_ID IS THE SINGLE BEST-MATCHING ROW'S OWN ID, NOT A SEPARATE PARSE
-- OF reference_no, AND NOT A PLAIN JOIN. design-domain.md's literal (b) step
-- reads "CRE_REQ_ID = CAST(TRIM(reference_no) AS UNSIGNED)", but a legacy
-- reference_no that is blank or non-numeric would make that CAST return 0
-- (MySQL truncates rather than errors) — an invalid id that violates
-- fk_txnpay_credit for exactly the rows ck_txnpay_credit requires one on. And
-- a plain JOIN on timestamp+amount could in principle match more than one
-- rc_credit_req row to the same header (two credit sales of the same amount
-- a couple of seconds apart), which would silently multiply payment lines.
-- The correlated subquery below picks exactly one — the closest in time —
-- deterministically, same as a human reading the two tables side by side
-- would.
INSERT INTO rc_txn_payment (TXN_ID, SEQ_NO, LINE_TYPE, AMOUNT, REFERENCE_NO, CRE_REQ_ID, CRE_DTTM)
SELECT x.TXN_ID, x.SEQ_NO, x.LINE_TYPE, x.AMOUNT, x.REFERENCE_NO, x.CRE_REQ_ID, x.CRE_DTTM
FROM (
    SELECT u.TXN_ID, u.LINE_TYPE, u.AMOUNT, u.REFERENCE_NO, u.CRE_REQ_ID, u.CRE_DTTM,
           ROW_NUMBER() OVER (PARTITION BY u.TXN_ID ORDER BY u.sort_key) AS SEQ_NO
    FROM (
        -- The cash portion: one line per header where amt_tndred > 0.
        --
        -- ⚠ amt_tndred MINUS THE CHANGE, NOT amt_tndred ALONE. Found by
        -- rehearsing this migration against a copy of the real restore
        -- (next-session-s6.md's circuit breaker) before running it for real:
        -- amt_tndred is what the customer HANDED OVER, and on an ordinary
        -- cash sale with change (amt_returned > 0, the OTHER meaning that
        -- column carries alongside the negative credit/UPI marker (d) reads
        -- below) that includes money that went straight back to them. Taking
        -- amt_tndred as-is overstated the CASH line by the change on every
        -- such header — 44,559 of them against the restore, ₹43,07,773 in
        -- aggregate. GREATEST(h.amt_returned, 0) is 0 on a negative-amt_returned
        -- (credit/UPI) header, so this one expression is correct for both: the
        -- TENDER_IDENTITY invariant (amt_tndred - amt_returned = txn_total_amt)
        -- is exactly what this now computes.
        --
        -- ⚠ STAYS `> 0`, DOES NOT WIDEN TO `<> 0`. One real header (of
        -- 73,474) carries a NEGATIVE amt_tndred/txn_total_amt with
        -- amt_returned = 0 — self-consistent under TENDER_IDENTITY (so it
        -- never lands in that baseline) and not a credit/UPI marker either.
        -- A first attempt at this fix widened the filter to `<> 0` and
        -- inserted -60.00 as the CASH amount, which does balance the header —
        -- and violates `ck_txnpay_amount CHECK (AMOUNT > 0)` (V12), the same
        -- constraint every live settlement line is held to
        -- (`TenderPlan.of`: "A payment line must be more than zero"). There
        -- is no valid positive-magnitude tender line for a negative-total
        -- header, so this is NEGATIVE_TOTAL below, not a wider WHERE clause —
        -- flag, never guess, the same principle UNPAIRABLE_NONCASH already
        -- uses for the shape below it.
        SELECT h.TXN_ID,
               'CASH' AS LINE_TYPE,
               (h.amt_tndred - GREATEST(h.amt_returned, 0)) AS AMOUNT,
               NULL AS REFERENCE_NO,
               NULL AS CRE_REQ_ID,
               h.TXN_DTTM AS CRE_DTTM,
               1 AS sort_key
        FROM rc_txn_header h
        WHERE h.amt_tndred > 0

        UNION ALL

        -- The non-cash portion: one line per backed-up CRDT detail row,
        -- reclassified CRDT vs UPI by who it was charged to.
        SELECT nc.TXN_ID,
               CASE WHEN cr.CUST_ID IN (269, 323, 409) THEN 'UPI' ELSE 'CRDT' END AS LINE_TYPE,
               nc.AMOUNT,
               NULL AS REFERENCE_NO,
               cr.CRE_REQ_ID,
               nc.CRE_DTTM,
               2 AS sort_key
        FROM (
            SELECT b.TXN_ID,
                   -b.amount AS AMOUNT,
                   h.TXN_DTTM AS CRE_DTTM,
                   (SELECT cr2.CRE_REQ_ID FROM rc_credit_req cr2
                     WHERE cr2.req_type = 'DBT'
                       AND cr2.req_amt = h.amt_returned
                       AND cr2.CRED_DTTM BETWEEN h.TXN_DTTM - INTERVAL 2 SECOND
                                             AND h.TXN_DTTM + INTERVAL 2 SECOND
                     ORDER BY ABS(TIMESTAMPDIFF(MICROSECOND, cr2.CRED_DTTM, h.TXN_DTTM))
                     LIMIT 1
                   ) AS matched_cre_req_id
            FROM rc_txn_details_crdt_bkp b
            JOIN rc_txn_header h ON h.TXN_ID = b.TXN_ID
            WHERE NOT EXISTS (
                SELECT 1 FROM rc_migration_defect_baseline m
                 WHERE m.CHECK_CODE = 'UNPAIRABLE_NONCASH' AND m.TXN_ID = b.TXN_ID
            )
        ) nc
        JOIN rc_credit_req cr ON cr.CRE_REQ_ID = nc.matched_cre_req_id
    ) u
) x
-- The coexistence guard (see the file header): never touch a header the new
-- write paths have already posted a tender for.
WHERE NOT EXISTS (SELECT 1 FROM rc_txn_payment p WHERE p.TXN_ID = x.TXN_ID);

-- ============================================================================
-- (d) Zero the negative amt_returned — STRICTLY AFTER (c)
-- ============================================================================
-- ⚠ ORDER IS LOAD-BEARING. amt_returned < 0 is the only marker (c) reads to
-- find the non-cash portion at all; running this first erases it before it
-- can be used (log §9.4's corrected step order). Naturally idempotent: after
-- the first successful run every qualifying row already reads 0, so a retry
-- matches nothing.
UPDATE rc_txn_header SET amt_returned = 0 WHERE amt_returned < 0;

-- ============================================================================
-- (e) Backfill rc_credit_req.TXN_ID from the backup
-- ============================================================================
-- ⚠ rc_credit_req.TXN_ID IS V28's COLUMN, NOT V17's, AND V13 CANNOT ASSUME
-- V28 HAS ALREADY RUN. On every real database (the developer restore,
-- production) it has — V20-V34 are already applied there, which is the
-- whole reason V13-V19 need the one-time out-of-order override this file's
-- own header and db/migration/README.md document. But `out-of-order=false`
-- imposes no such ordering on a FRESH database: with nothing yet applied,
-- Flyway simply walks every version ascending, so V13 runs at position 13,
-- fourteen migrations before V28 ever adds this column. Every Testcontainers
-- test in this project that boots a fresh container past V13 hit exactly
-- this — "Unknown column 'c.TXN_ID'" — the moment this file existed, which
-- is what caught it.
--
-- The fix is for V13 to guarantee the column (and V28's FK and index on it)
-- exist itself, using V28's OWN guard condition — whether CRE_BY exists —
-- so the two migrations converge regardless of which one a given database
-- reaches first:
--   * real databases (V28 already ran): CRE_BY already exists, so this
--     block is a no-op and V13 proceeds straight to using the column V28
--     created;
--   * a fresh database (V13 reaches here first): this block creates
--     EXACTLY what V28 would have — same columns, same FK, same index — so
--     that when V28 later finds CRE_BY already present, ITS OWN guard skips
--     its ALTER entirely, and neither migration conflicts with the other.
-- This is not V13 taking over V28's design intent — CRE_BY and NOTE stay
-- unpopulated here, exactly as V28 left them for history. It is V13 making
-- itself safe to run before OR after V28, which out-of-order=false does not
-- otherwise guarantee.
SET @col_exists = (
    SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rc_credit_req' AND COLUMN_NAME = 'CRE_BY'
);
SET @sql = IF(
    @col_exists = 0,
    'ALTER TABLE rc_credit_req
        ADD COLUMN CRE_BY INT          NULL,
        ADD COLUMN NOTE   VARCHAR(255) NULL,
        ADD COLUMN TXN_ID MEDIUMINT    NULL,
        ADD KEY idx_credit_txn (TXN_ID),
        ADD CONSTRAINT fk_credit_creby FOREIGN KEY (CRE_BY)
            REFERENCES rc_user (id) ON DELETE SET NULL,
        ADD CONSTRAINT fk_credit_txn FOREIGN KEY (TXN_ID)
            REFERENCES rc_txn_header (TXN_ID)',
    'SELECT ''rc_credit_req.CRE_BY exists'' AS Info'
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- Links each legacy credit-tab row back to the settlement it arose from,
-- which V17 can then foreign-key. Idempotent regardless of prior run state:
-- re-assigning the same TXN_ID a second time is a no-op.
UPDATE rc_credit_req c
  JOIN rc_txn_details_crdt_bkp b
    ON b.reference_no REGEXP '^[0-9]+$'
   AND CAST(b.reference_no AS UNSIGNED) = c.CRE_REQ_ID
   SET c.TXN_ID = b.TXN_ID;

-- ============================================================================
-- (f) Delete the migrated CRDT rows from rc_txn_details
-- ============================================================================
-- Scoped to exactly the backed-up rows by SEQ_NO (globally unique, V11's
-- uk_txn_details_seq) rather than a blanket WHERE txn_flg='CRDT' — precise
-- against exactly what (a) backed up and (b)/(c) migrated, regardless of
-- what else might ever carry that flag. Naturally idempotent: after the
-- first run these rows no longer exist, so a retry deletes nothing.
DELETE FROM rc_txn_details
 WHERE SEQ_NO IN (SELECT SEQ_NO FROM rc_txn_details_crdt_bkp);

SELECT 'V13: complete.' AS Status;
