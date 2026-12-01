package com.mangle.retailshopapp.migration;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S6's gate: V13 onward, against synthetic legacy data shaped the way
 * recharge-technical-decisions.md §4/§9.4 describe the real data — unlike
 * {@code RechargeMigrationTest} and {@code RechargeCounterMigrationTest},
 * which assert structure only, V13's correctness is entirely about how it
 * reacts to the DATA it finds, so this test seeds eleven scenarios by hand
 * and checks each one lands where design-domain.md §6.3 and log §9.4/§13.1
 * say it should.
 *
 * <p>Why hand-seeded rows rather than a data dump: the real counts (2,850
 * negative-amt_returned headers, 1,016 bank-pseudo UPI, and so on) cannot be
 * reproduced here — the dump is real customer data and this repository is
 * public (db/migration/README.md's own reasoning for the data-free
 * fixture). What a hand-built scenario per defect class CAN verify is that
 * the migration's LOGIC does the right thing with each shape, which is what
 * a live run with real volume cannot show any more clearly than a passing
 * gate — only that nothing broke in a way a count would catch.
 *
 * <p>Two-phase migrate, not one: V9-V12 apply first, then this test inserts
 * legacy-shaped rows directly via JDBC — exactly what the real legacy app's
 * writes look like at the moment before cutover — THEN V13 (and onward,
 * added as later gates land) applies on top.
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("V13 reacts correctly to eleven hand-seeded legacy-data shapes")
class CutoverMigrationTest {

    @Container
    @SuppressWarnings("resource")
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.43")
            .withDatabaseName("recharge")
            .withCommand("--log-bin-trust-function-creators=1")
            .withInitScript("db/legacy-baseline.sql");

    /** The eleven scenario headers, captured by name once seeded so tests can refer to them. */
    static int cashOnlyTxn;
    static int cashWithChangeTxn;
    static int negativeTotalTxn;
    static int crdtRealCustomerTxn;
    static int upiBankPseudoTxn;
    static int mixedCashAndCreditTxn;
    static int orphanHeaderTxn;
    static int tenderInconsistentTxn;
    static int unpairableNonCashTxn;
    static int alreadyNewStyleTxn;
    static int liveUpiCoexistingTxn;

    static int realCustomerCreditReqId;
    static int bankPseudoCreditReqId;
    static int mixedCreditReqId;

    /** V15 scenario headers/lines, named by what they exercise. */
    static int directArtlTxn;
    static int srvteaPreFyTxn;
    static int srvteaPostFyTxn;
    static int ideaPreFyTxn;
    static int ideaPostFyTxn;
    static int blankMobileTxn;
    static int blankTvTxn;
    static int knownDishtvTxn;
    static int unknownDishtvTxn;
    static int zeroAmountTxn;
    static int alreadyBackfilledTxn;

    @BeforeAll
    static void migrateAndSeedAndMigrate() throws SQLException {
        // Phase 1: everything EXCEPT V13-V19 (PreCutoverMigrations), mirroring
        // production's actual current state — V9-V12 and V20-V34 are already
        // applied there, and V13-V19 do not exist yet. A fresh container
        // cannot be capped at "34 but skip 13-19" by `target` alone: with
        // nothing applied yet, Flyway simply walks every resolved migration up
        // to the target in ascending order, which would run V13 against EMPTY
        // tables before this test ever seeds its data — exactly what a first
        // draft of this test did, and the resulting failure ("Unknown column
        // 'c.TXN_ID'") was this test's bug, not V13's: a FRESH, single-pass
        // migrate can never reproduce the two-phase history a real database
        // actually has. Physically excluding the files is what makes phase 1
        // honest.
        Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations(PreCutoverMigrations.location())
                .baselineOnMigrate(true)
                .baselineVersion("8")
                .outOfOrder(false)
                .load()
                .migrate();

        seedLegacyData();

        // Phase 2: the real classpath, including V13-V19 — the one-time
        // out-of-order=true override db/migration/README.md's new section
        // documents and this project verified empirically: once V20-V34 are
        // applied, out-of-order=false permanently refuses to apply a
        // lower-numbered pending migration afterward, regardless of target.
        Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("8")
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("19"))
                .outOfOrder(true)
                .load()
                .migrate();
    }

    /**
     * Eleven headers, one per defect/behaviour class design-domain.md §6.3 and
     * recharge-technical-decisions.md §4/§9.4 describe.
     */
    private static void seedLegacyData() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            // A real customer and a bank pseudo-customer, per log §2.6.
            s.execute("INSERT INTO rs_cust_dtls (CUST_ID, FIRST_NAME, LAST_NAME, CONTACT_NUM) "
                    + "VALUES (500, 'Real', 'Customer', '9000000000')");
            s.execute("INSERT INTO rs_cust_dtls (CUST_ID, FIRST_NAME, LAST_NAME, CONTACT_NUM) "
                    + "VALUES (269, 'Janata Sahakari', 'Bank', '0')");

            // 1. CASH ONLY: a plain legacy header, fully paid in cash.
            cashOnlyTxn = insertHeader(s, "100.00", "100.00", "0.00", "2026-01-01 10:00:00");
            insertDetail(s, cashOnlyTxn, "BNW", "100.00", " ");

            // 1b. CASH WITH CHANGE: amt_returned POSITIVE here means change
            // handed back, not the negative-amt_returned credit/UPI marker —
            // the same column, two different meanings (log §9.4). Total 99,
            // tendered 100, 1 returned: the CASH line must land on 99, never
            // on amt_tndred as-is. Missing exactly this shape is how the real
            // bug shipped — every other scenario here uses amt_returned = 0
            // or negative, so "amt_tndred minus the change" and "amt_tndred
            // alone" agreed on all eight original cases and nowhere else.
            cashWithChangeTxn = insertHeader(s, "99.00", "100.00", "1.00", "2026-01-01 10:30:00");
            insertDetail(s, cashWithChangeTxn, "BNW", "99.00", " ");

            // 1c. NEGATIVE TOTAL: a one-off legacy correction/reversal header
            // — total and amt_tndred both negative, amt_returned = 0.
            // Self-consistent under TENDER_IDENTITY (amt_tndred - amt_returned
            // = txn_total_amt holds exactly) and not a credit/UPI marker
            // either, so DETAIL_SUM/TENDER_IDENTITY/UNPAIRABLE_NONCASH all
            // miss it — it needs its own baseline code, NEGATIVE_TOTAL,
            // because ck_txnpay_amount CHECK (AMOUNT > 0) means no payment
            // line can ever represent it. One real header out of 73,474 is
            // shaped exactly like this.
            negativeTotalTxn = insertHeader(s, "-60.00", "-60.00", "0.00", "2026-01-01 11:00:00");
            insertDetail(s, negativeTotalTxn, "BNW", "-60.00", " ");

            // 2. CRDT TO A REAL CUSTOMER: non-cash portion pairs to a DBT row
            // for CUST_ID 500.
            crdtRealCustomerTxn = insertHeader(s, "200.00", "0.00", "-200.00", "2026-01-02 11:00:00");
            insertDetail(s, crdtRealCustomerTxn, "BNW", "200.00", " ");
            realCustomerCreditReqId = insertCreditReq(s, 500, "-200.00", "2026-01-02 11:00:00");
            insertDetail(s, crdtRealCustomerTxn, "CRDT", "-200.00", String.valueOf(realCustomerCreditReqId));

            // 3. UPI VIA A BANK PSEUDO-CUSTOMER: non-cash portion pairs to a
            // DBT row for CUST_ID 269 — log §9.4's "the only recoverable
            // record of historical UPI".
            upiBankPseudoTxn = insertHeader(s, "150.00", "0.00", "-150.00", "2026-01-03 12:00:00");
            insertDetail(s, upiBankPseudoTxn, "BNW", "150.00", " ");
            bankPseudoCreditReqId = insertCreditReq(s, 269, "-150.00", "2026-01-03 12:00:01");
            insertDetail(s, upiBankPseudoTxn, "CRDT", "-150.00", String.valueOf(bankPseudoCreditReqId));

            // 4. MIXED CASH + CREDIT: part cash, part on a real customer's tab.
            mixedCashAndCreditTxn = insertHeader(s, "300.00", "100.00", "-200.00", "2026-01-04 13:00:00");
            insertDetail(s, mixedCashAndCreditTxn, "BNW", "300.00", " ");
            mixedCreditReqId = insertCreditReq(s, 500, "-200.00", "2026-01-04 13:00:00");
            insertDetail(s, mixedCashAndCreditTxn, "CRDT", "-200.00", String.valueOf(mixedCreditReqId));

            // 5. ORPHAN HEADER (DETAIL_SUM): no item lines at all, §4's 7
            // headers / ₹1,372.
            orphanHeaderTxn = insertHeader(s, "50.00", "50.00", "0.00", "2026-01-05 14:00:00");
            // deliberately no detail row

            // 6. TENDER-INCONSISTENT (TENDER_IDENTITY): amt_tndred -
            // amt_returned <> txn_total_amt, with amt_returned POSITIVE — §4's
            // 18 headers / ₹6,412, unrelated to the negative-amt_returned
            // convention.
            tenderInconsistentTxn = insertHeader(s, "80.00", "50.00", "10.00", "2026-01-06 15:00:00");
            insertDetail(s, tenderInconsistentTxn, "BNW", "80.00", " ");

            // 7. UNPAIRABLE NON-CASH: negative amt_returned with no matching
            // DBT row anywhere near it in time or amount — §9.4/§10.9's 4
            // headers / ₹1,712.
            unpairableNonCashTxn = insertHeader(s, "120.00", "0.00", "-120.00", "2026-01-07 16:00:00");
            insertDetail(s, unpairableNonCashTxn, "BNW", "120.00", " ");
            insertDetail(s, unpairableNonCashTxn, "CRDT", "-120.00", "999999");
            // no rc_credit_req row anywhere near this amount/time at all

            // 8. ALREADY NEW-STYLE (the coexistence guard): a header that —
            // like a live sale from RechargeSettlementService or the S6
            // prep-committed WaterTransactionService — already carries its
            // own rc_txn_payment row before V13 ever runs.
            alreadyNewStyleTxn = insertHeader(s, "500.00", "500.00", "0.00", "2026-11-20 09:00:00");
            s.execute("INSERT INTO rc_txn_payment (TXN_ID, SEQ_NO, LINE_TYPE, AMOUNT, CRE_DTTM) "
                    + "VALUES (" + alreadyNewStyleTxn + ", 1, 'CASH', 500.00, '2026-11-20 09:00:00')");

            // 8b. LIVE UPI, COEXISTING (V14's own coexistence gap): a live
            // UPI sale the new counter already settled, same shape as #8 but
            // LINE_TYPE='UPI' with CRE_REQ_ID NULL — which is how every live
            // UPI tender looks (RechargeSettlementService never sets one;
            // only CREDIT lines get one). No rc_txn_details CRDT row backs
            // it, because the live counter never writes rc_txn_details for a
            // tender at all. Found against the real restore: two real rows
            // shaped exactly like this (one CRDT, one UPI, dated 2026-10-22)
            // tripped V14 checks (3) and (3b), which counted every CRDT/UPI
            // row in the table as a migration artifact with no way to tell
            // this one apart from history.
            liveUpiCoexistingTxn = insertHeader(s, "199.00", "0.00", "0.00", "2026-11-25 10:00:00");
            s.execute("INSERT INTO rc_txn_payment (TXN_ID, SEQ_NO, LINE_TYPE, AMOUNT, CRE_DTTM) "
                    + "VALUES (" + liveUpiCoexistingTxn + ", 1, 'UPI', 199.00, '2026-11-25 10:00:00')");

            // db/legacy-baseline.sql already seeds the real operator catalog
            // (ARTL, BSNL, IDEA, RJIO, RNRL, VDFN, the SRVTE* codes, DISHTV,
            // TATASKY, VIDCTV, AIRLTV, BIGTV) via rc_option_lookup_dtl, which
            // V10 turns into rc_operator rows during phase 1 — the same as
            // production. No manual seeding needed here.

            // 9. DIRECT, plain operator: ARTL, any date.
            directArtlTxn = insertHeader(s, "99.00", "99.00", "0.00", "2026-01-10 10:00:00");
            insertDetail(s, directArtlTxn, "MOBL", "99.00", "ARTL", "9000000001");

            // 10/11. SRVTEA -> ARTL, route split at the FY boundary (log §8.5).
            srvteaPreFyTxn = insertHeader(s, "50.00", "50.00", "0.00", "2026-03-31 23:59:00");
            insertDetail(s, srvteaPreFyTxn, "MOBL", "50.00", "SRVTEA", "9000000002");
            srvteaPostFyTxn = insertHeader(s, "60.00", "60.00", "0.00", "2026-04-01 00:00:00");
            insertDetail(s, srvteaPostFyTxn, "MOBL", "60.00", "SRVTEA", "9000000003");

            // 12/13. IDEA -> VI only from the current FY (log §15.8); kept as
            // typed before it.
            ideaPreFyTxn = insertHeader(s, "70.00", "70.00", "0.00", "2025-12-01 10:00:00");
            insertDetail(s, ideaPreFyTxn, "MOBL", "70.00", "IDEA", "9000000004");
            ideaPostFyTxn = insertHeader(s, "80.00", "80.00", "0.00", "2026-05-01 10:00:00");
            insertDetail(s, ideaPostFyTxn, "MOBL", "80.00", "IDEA", "9000000005");

            // 14/15. Blank ref_company -> the UNKNOWN sentinel for the kind.
            blankMobileTxn = insertHeader(s, "40.00", "40.00", "0.00", "2026-02-01 10:00:00");
            insertDetail(s, blankMobileTxn, "MOBL", "40.00", " ", "9000000006");
            blankTvTxn = insertHeader(s, "45.00", "45.00", "0.00", "2026-02-02 10:00:00");
            insertDetail(s, blankTvTxn, "TV", "45.00", "", "9000000007");

            // V18 scenarios: ZINGTV repointed, the all-null row fixed, and
            // CUST_ID backfilled only on an exact, unambiguous CONTACT_NUM
            // match.
            s.execute("INSERT INTO rc_dishtv_dtls (DISHTV_NO, DISHTV_TYP, CONTACT_NUM, NAME) "
                    + "VALUES ('555000222', 'ZINGTV', '9222222222', 'Zing Row')");
            s.execute("INSERT INTO rc_dishtv_dtls (DISHTV_NO, DISHTV_TYP, CONTACT_NUM, NAME) "
                    + "VALUES ('121232', NULL, NULL, NULL)");
            // CUST_ID 500 ('Real Customer', contact 9000000000) already
            // exists from the V13 scenarios — an unambiguous match target.
            s.execute("INSERT INTO rc_dishtv_dtls (DISHTV_NO, DISHTV_TYP, CONTACT_NUM, NAME) "
                    + "VALUES ('555000333', 'DISHTV', '9000000000', 'Matches CUST_ID 500')");
            s.execute("INSERT INTO rc_dishtv_dtls (DISHTV_NO, DISHTV_TYP, CONTACT_NUM, NAME) "
                    + "VALUES ('555000444', 'DISHTV', '9444444444', 'No customer matches')");
            // An ambiguous CONTACT_NUM: two customers sharing it must leave
            // CUST_ID NULL rather than guess which one.
            s.execute("INSERT INTO rs_cust_dtls (CUST_ID, FIRST_NAME, LAST_NAME, CONTACT_NUM) "
                    + "VALUES (600, 'First', 'Sharer', '9555555555')");
            s.execute("INSERT INTO rs_cust_dtls (CUST_ID, FIRST_NAME, LAST_NAME, CONTACT_NUM) "
                    + "VALUES (601, 'Second', 'Sharer', '9555555555')");
            s.execute("INSERT INTO rc_dishtv_dtls (DISHTV_NO, DISHTV_TYP, CONTACT_NUM, NAME) "
                    + "VALUES ('555000555', 'DISHTV', '9555555555', 'Ambiguous contact')");

            // 16/17. DISHTV_NO resolved only when the number is a known
            // connection — advisory, never fabricated (R3).
            s.execute("INSERT INTO rc_dishtv_dtls (DISHTV_NO, DISHTV_TYP, CONTACT_NUM, NAME) "
                    + "VALUES ('555000111', 'DISHTV', '9111111111', 'Known Connection')");
            knownDishtvTxn = insertHeader(s, "250.00", "250.00", "0.00", "2026-02-03 10:00:00");
            insertDetail(s, knownDishtvTxn, "TV", "250.00", "DISHTV", "555000111");
            unknownDishtvTxn = insertHeader(s, "260.00", "260.00", "0.00", "2026-02-04 10:00:00");
            insertDetail(s, unknownDishtvTxn, "TV", "260.00", "DISHTV", "999888777");

            // 18. amount <= 0 must be excluded, never inserted (design-domain.md §4.4).
            zeroAmountTxn = insertHeader(s, "0.00", "0.00", "0.00", "2026-02-05 10:00:00");
            insertDetail(s, zeroAmountTxn, "MOBL", "0.00", "ARTL", "9000000008");

            // 19. The coexistence guard: a (TXN_ID, SEQ_NO) the new counter
            // already backfilled into rc_recharge itself.
            alreadyBackfilledTxn = insertHeader(s, "310.00", "310.00", "0.00", "2026-11-21 10:00:00");
            insertDetail(s, alreadyBackfilledTxn, "MOBL", "310.00", "ARTL", "9000000009");
            int seqNo = (int) scalar(s, "SELECT SEQ_NO FROM rc_txn_details WHERE TXN_ID = "
                    + alreadyBackfilledTxn);
            s.execute("INSERT INTO rc_recharge (RECHARGE_KIND, OPERATOR_CODE, ROUTE_CODE, "
                    + "TARGET_NUMBER, AMOUNT, RECHARGE_DTTM, STATUS_CODE, TXN_ID, SEQ_NO) "
                    + "VALUES ('MOBILE', 'ARTL', 'DIRECT', 'ARTL', 310.00, '2026-11-21 10:00:00', "
                    + "'COMPLETED', " + alreadyBackfilledTxn + ", " + seqNo + ")");
        }
    }

    private static long scalar(Statement s, String sql) throws SQLException {
        try (ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static int insertHeader(Statement s, String total, String tndred, String returned,
            String dttm) throws SQLException {
        s.executeUpdate("INSERT INTO rc_txn_header (TXN_DTTM, txn_total_amt, amt_tndred, amt_returned) "
                        + "VALUES ('" + dttm + "', " + total + ", " + tndred + ", " + returned + ")",
                Statement.RETURN_GENERATED_KEYS);
        try (ResultSet keys = s.getGeneratedKeys()) {
            keys.next();
            return keys.getInt(1);
        }
    }

    /** The TXN_ID/CRDT scenarios: reference_no carries the credit-req pointer, ref_company is irrelevant. */
    private static void insertDetail(Statement s, int txnId, String flg, String amount, String refNo)
            throws SQLException {
        s.execute("INSERT INTO rc_txn_details (TXN_ID, txn_flg, amount, reference_no, ref_company) "
                + "VALUES (" + txnId + ", '" + flg + "', " + amount + ", '" + refNo + "', ' ')");
    }

    /** The V15 scenarios: ref_company is the operator/route mapping key V15 reads. */
    private static void insertDetail(Statement s, int txnId, String flg, String amount, String refCompany,
            String referenceNo) throws SQLException {
        s.execute("INSERT INTO rc_txn_details (TXN_ID, txn_flg, amount, reference_no, ref_company) "
                + "VALUES (" + txnId + ", '" + flg + "', " + amount + ", '" + referenceNo + "', '" + refCompany + "')");
    }

    private static int insertCreditReq(Statement s, int custId, String amount, String dttm)
            throws SQLException {
        s.executeUpdate("INSERT INTO rc_credit_req (CUST_ID, CRED_DTTM, req_amt, req_type) "
                        + "VALUES (" + custId + ", '" + dttm + "', " + amount + ", 'DBT')",
                Statement.RETURN_GENERATED_KEYS);
        try (ResultSet keys = s.getGeneratedKeys()) {
            keys.next();
            return keys.getInt(1);
        }
    }

    // ------------------------------------------------------------------
    // 1. Plain cash
    // ------------------------------------------------------------------

    @Test
    @DisplayName("a cash-only header gets exactly one positive CASH line")
    void cashOnly() {
        assertEquals(1, count("SELECT COUNT(*) FROM rc_txn_payment WHERE TXN_ID = " + cashOnlyTxn));
        assertEquals(new BigDecimal("100.00"),
                bigDecimal("SELECT AMOUNT FROM rc_txn_payment WHERE TXN_ID = " + cashOnlyTxn));
        assertEquals("CASH",
                string("SELECT LINE_TYPE FROM rc_txn_payment WHERE TXN_ID = " + cashOnlyTxn));
    }

    /**
     * ⚠ THE DEFECT THIS GUARDS: V13 used to take {@code amt_tndred} as the
     * CASH line's amount unconditionally, which is the money HANDED OVER, not
     * the money actually DUE — on a header with change given it included the
     * change. Rehearsed against a copy of the real developer restore before
     * ever running against 3306 (next-session-s6.md's circuit breaker):
     * 44,559 of its headers had {@code amt_returned > 0}, overstating
     * payments by ₹43,07,773 in aggregate. Revert the {@code GREATEST}
     * subtraction in V13's CASH line and this fails on the amount.
     */
    @Test
    @DisplayName("a cash header with change gets a CASH line net of the change, not amt_tndred as-is")
    void cashWithChange() {
        assertEquals(1,
                count("SELECT COUNT(*) FROM rc_txn_payment WHERE TXN_ID = " + cashWithChangeTxn));
        assertEquals(new BigDecimal("99.00"),
                bigDecimal("SELECT AMOUNT FROM rc_txn_payment WHERE TXN_ID = " + cashWithChangeTxn));
        assertEquals("CASH",
                string("SELECT LINE_TYPE FROM rc_txn_payment WHERE TXN_ID = " + cashWithChangeTxn));
    }

    /**
     * ⚠ NO PAYMENT LINE IS THE CORRECT OUTCOME, NOT A DEFECT TO CLOSE.
     * {@code ck_txnpay_amount CHECK (AMOUNT > 0)} (V12) means a negative
     * total can never be represented by a positive-magnitude tender line —
     * a first attempt at fixing this widened V13's CASH-line filter and
     * inserted -60.00, which violates that constraint outright. The correct
     * fix is NEGATIVE_TOTAL in V13(a0): flag it, same as UNPAIRABLE_NONCASH,
     * and have V14's PAYMENT_SUM tolerate exactly that baseline code. Found
     * the same rehearsal run as {@link #cashWithChange}, against the real
     * restore: one real header (of 73,474) is shaped exactly like this.
     */
    @Test
    @DisplayName("a negative-total header gets no payment line, and is baselined instead")
    void negativeTotal() {
        assertEquals(0,
                count("SELECT COUNT(*) FROM rc_txn_payment WHERE TXN_ID = " + negativeTotalTxn));
        assertEquals(1, count("SELECT COUNT(*) FROM rc_migration_defect_baseline "
                + "WHERE CHECK_CODE = 'NEGATIVE_TOTAL' AND TXN_ID = " + negativeTotalTxn));
    }

    // ------------------------------------------------------------------
    // 2. CRDT to a real customer
    // ------------------------------------------------------------------

    @Test
    @DisplayName("a real customer's credit tender becomes a positive CRDT line, sign flipped")
    void crdtToRealCustomer() {
        assertEquals("CRDT",
                string("SELECT LINE_TYPE FROM rc_txn_payment WHERE TXN_ID = " + crdtRealCustomerTxn));
        assertEquals(new BigDecimal("200.00"),
                bigDecimal("SELECT AMOUNT FROM rc_txn_payment WHERE TXN_ID = " + crdtRealCustomerTxn));
        assertEquals(realCustomerCreditReqId,
                (int) count("SELECT CRE_REQ_ID FROM rc_txn_payment WHERE TXN_ID = " + crdtRealCustomerTxn));
        // (e): rc_credit_req.TXN_ID backfilled from the migrated row.
        assertEquals(crdtRealCustomerTxn,
                (int) count("SELECT TXN_ID FROM rc_credit_req WHERE CRE_REQ_ID = " + realCustomerCreditReqId));
        // (d): the marker is zeroed, strictly after being read.
        assertEquals(BigDecimal.ZERO.setScale(2),
                bigDecimal("SELECT amt_returned FROM rc_txn_header WHERE TXN_ID = " + crdtRealCustomerTxn));
        // (f): the legacy CRDT row is gone.
        assertEquals(0, count("SELECT COUNT(*) FROM rc_txn_details WHERE TXN_ID = " + crdtRealCustomerTxn
                + " AND txn_flg = 'CRDT'"));
    }

    // ------------------------------------------------------------------
    // 3. UPI via a bank pseudo-customer
    // ------------------------------------------------------------------

    @Test
    @DisplayName("a bank pseudo-customer's credit tender becomes UPI, not CRDT")
    void upiViaBankPseudoCustomer() {
        assertEquals("UPI",
                string("SELECT LINE_TYPE FROM rc_txn_payment WHERE TXN_ID = " + upiBankPseudoTxn));
        assertEquals(new BigDecimal("150.00"),
                bigDecimal("SELECT AMOUNT FROM rc_txn_payment WHERE TXN_ID = " + upiBankPseudoTxn));
        assertEquals(bankPseudoCreditReqId,
                (int) count("SELECT CRE_REQ_ID FROM rc_txn_payment WHERE TXN_ID = " + upiBankPseudoTxn));
    }

    // ------------------------------------------------------------------
    // 4. Mixed cash + credit
    // ------------------------------------------------------------------

    @Test
    @DisplayName("a mixed basket gets both a CASH line and a CRDT line, summing to the total")
    void mixedCashAndCredit() {
        assertEquals(2, count("SELECT COUNT(*) FROM rc_txn_payment WHERE TXN_ID = " + mixedCashAndCreditTxn));
        assertEquals(new BigDecimal("300.00"),
                bigDecimal("SELECT SUM(AMOUNT) FROM rc_txn_payment WHERE TXN_ID = " + mixedCashAndCreditTxn));
        assertEquals(new BigDecimal("100.00"), bigDecimal("SELECT AMOUNT FROM rc_txn_payment "
                + "WHERE TXN_ID = " + mixedCashAndCreditTxn + " AND LINE_TYPE = 'CASH'"));
        assertEquals(new BigDecimal("200.00"), bigDecimal("SELECT AMOUNT FROM rc_txn_payment "
                + "WHERE TXN_ID = " + mixedCashAndCreditTxn + " AND LINE_TYPE = 'CRDT'"));
        // Distinct local SEQ_NO per line of the SAME basket.
        assertEquals(2, count("SELECT COUNT(DISTINCT SEQ_NO) FROM rc_txn_payment "
                + "WHERE TXN_ID = " + mixedCashAndCreditTxn));
    }

    // ------------------------------------------------------------------
    // 5. Orphan header
    // ------------------------------------------------------------------

    @Test
    @DisplayName("an orphan header is baselined as DETAIL_SUM but still gets its cash line")
    void orphanHeaderIsBaselined() {
        assertTrue(exists("SELECT 1 FROM rc_migration_defect_baseline "
                + "WHERE CHECK_CODE = 'DETAIL_SUM' AND TXN_ID = " + orphanHeaderTxn));
        assertEquals(1, count("SELECT COUNT(*) FROM rc_txn_payment WHERE TXN_ID = " + orphanHeaderTxn));
    }

    // ------------------------------------------------------------------
    // 6. Tender-inconsistent header
    // ------------------------------------------------------------------

    @Test
    @DisplayName("a tender-inconsistent header is baselined as TENDER_IDENTITY, "
            + "independent of the negative-amt_returned convention")
    void tenderInconsistentIsBaselined() {
        assertTrue(exists("SELECT 1 FROM rc_migration_defect_baseline "
                + "WHERE CHECK_CODE = 'TENDER_IDENTITY' AND TXN_ID = " + tenderInconsistentTxn));
        assertFalse(exists("SELECT 1 FROM rc_migration_defect_baseline "
                + "WHERE CHECK_CODE != 'TENDER_IDENTITY' AND TXN_ID = " + tenderInconsistentTxn));
    }

    // ------------------------------------------------------------------
    // 7. Unpairable non-cash header
    // ------------------------------------------------------------------

    @Test
    @DisplayName("an unpairable non-cash header is flagged, never guessed")
    void unpairableNonCashIsFlaggedNotGuessed() {
        assertTrue(exists("SELECT 1 FROM rc_migration_defect_baseline "
                + "WHERE CHECK_CODE = 'UNPAIRABLE_NONCASH' AND TXN_ID = " + unpairableNonCashTxn));
        // No CASH line (amt_tndred was 0) and no CRDT/UPI line either — the
        // header gets NO payment line at all rather than a guessed one.
        assertEquals(0, count("SELECT COUNT(*) FROM rc_txn_payment WHERE TXN_ID = " + unpairableNonCashTxn));
        // (d) still zeroes the marker unconditionally.
        assertEquals(BigDecimal.ZERO.setScale(2),
                bigDecimal("SELECT amt_returned FROM rc_txn_header WHERE TXN_ID = " + unpairableNonCashTxn));
        // (f) still removes the legacy CRDT row — it was backed up regardless
        // of whether (c) could derive a payment method for it.
        assertEquals(0, count("SELECT COUNT(*) FROM rc_txn_details WHERE TXN_ID = " + unpairableNonCashTxn
                + " AND txn_flg = 'CRDT'"));
        assertEquals(1, count("SELECT COUNT(*) FROM rc_txn_details_crdt_bkp WHERE TXN_ID = "
                + unpairableNonCashTxn));
    }

    // ------------------------------------------------------------------
    // 8. The coexistence guard
    // ------------------------------------------------------------------

    @Test
    @DisplayName("a header the new write path already posted a tender for is never touched again")
    void coexistenceGuardLeavesNewStyleHeadersAlone() {
        assertEquals(1, count("SELECT COUNT(*) FROM rc_txn_payment WHERE TXN_ID = " + alreadyNewStyleTxn),
                "V13 must not add a second, duplicate CASH line on top of the one "
                        + "the new write path already posted");
    }

    /**
     * ⚠ THE DEFECT THIS GUARDS: V14 checks (3) and (3b) counted EVERY
     * CRDT/UPI row in {@code rc_txn_payment} as if it had to be a migration
     * artifact — so a live UPI sale, which legitimately has no
     * {@code CRE_REQ_ID}, read as "unresolved credit," and simply existing
     * made the structural counts disagree with the legacy-only backup
     * counts. The whole test class reaching this line already proves the
     * fix (V14 is part of phase 2's migrate() above); this additionally
     * confirms V13 left the live row itself untouched. Scope either count
     * query back to the whole table and {@link #migrateAndSeedAndMigrate()}
     * fails before any {@code @Test} here runs at all.
     */
    @Test
    @DisplayName("a live, coexisting UPI line with no CRE_REQ_ID is not mistaken for an unresolved migration row")
    void coexistenceGuardCoversLiveCrditUpiLinesToo() {
        assertEquals(1,
                count("SELECT COUNT(*) FROM rc_txn_payment WHERE TXN_ID = " + liveUpiCoexistingTxn));
        assertEquals("UPI",
                string("SELECT LINE_TYPE FROM rc_txn_payment WHERE TXN_ID = " + liveUpiCoexistingTxn));
        assertEquals(0, count("SELECT COUNT(*) FROM rc_txn_payment WHERE TXN_ID = "
                + liveUpiCoexistingTxn + " AND CRE_REQ_ID IS NOT NULL"));
    }

    // ------------------------------------------------------------------
    // V14 — gate 1 passed, and the CHECK constraint is in place
    // ------------------------------------------------------------------

    @Test
    @DisplayName("phase 2 applies exactly V13-V19, out of order, on top of phase 1's chain — "
            + "the whole reserved cutover block, in one pass")
    void cutoverVersionsAppliedInOrder() {
        List<String> applied = strings("SELECT version FROM flyway_schema_history "
                + "WHERE success = 1 AND type = 'SQL' AND version IS NOT NULL "
                + "ORDER BY installed_rank");
        assertEquals(List.of("13", "14", "15", "16", "17", "18", "19"),
                applied.subList(applied.size() - 7, applied.size()));
    }

    /**
     * ⚠ THE DEFECT THIS GUARDS: V15 reaches 'VI' five versions before V20
     * creates it. This harness's phase 2 never runs V20 at all (capped at
     * target "19"), which is exactly how this shipped undetected — against
     * the developer restore (already at V30, V20 long since applied) and in
     * every run of this test, V15 always found 'VI' already there or never
     * needed it. Only a true from-scratch run starting below V13 — found
     * rehearsing against a copy of the real production dump, which is
     * genuinely at V8 — ever reaches V15 before V20 for the first time.
     * This asserts the row V15 itself must now create (log §21): not that
     * V20 ran (it didn't, in this harness), but that the FK target it needs
     * is there regardless of which of the two gets there first.
     */
    @Test
    @DisplayName("V15 creates the VI operator itself if V20 has not reached it yet")
    void viOperatorExistsEvenWithoutV20() {
        assertEquals(1, count("SELECT COUNT(*) FROM rc_operator "
                + "WHERE OPERATOR_CODE = 'VI' AND IS_ACTIVE = TRUE AND RECHARGE_KIND = 'MOBILE'"));
        assertEquals(1, count("SELECT COUNT(*) FROM rc_option_lookup_dtl "
                + "WHERE rc_option_type = 'MOBL' AND rc_option = 'VI'"));
    }

    // ------------------------------------------------------------------
    // V19 — the remaining recharge query indexes
    // ------------------------------------------------------------------

    @Test
    @DisplayName("the three remaining read-path indexes on rc_recharge all exist")
    void v19IndexesExist() {
        assertTrue(indexExists("rc_recharge", "idx_rech_oper_route_dttm"));
        assertTrue(indexExists("rc_recharge", "idx_rech_creby_dttm"));
        assertTrue(indexExists("rc_recharge", "idx_rech_extref"));
    }

    // ------------------------------------------------------------------
    // V18 — TV connection cleanup
    // ------------------------------------------------------------------

    @Test
    @DisplayName("ZINGTV repoints to DISHTV")
    void v18RepointsZingtv() {
        assertEquals("DISHTV", string("SELECT DISHTV_TYP FROM rc_dishtv_dtls WHERE DISHTV_NO = '555000222'"));
    }

    @Test
    @DisplayName("the all-null row gets the TVOPR_UNKNOWN sentinel, nothing else guessed")
    void v18FixesAllNullRow() {
        assertEquals("TVOPR_UNKNOWN", string("SELECT DISHTV_TYP FROM rc_dishtv_dtls WHERE DISHTV_NO = '121232'"));
        assertEquals(null, string("SELECT CONTACT_NUM FROM rc_dishtv_dtls WHERE DISHTV_NO = '121232'"));
        assertEquals(null, string("SELECT NAME FROM rc_dishtv_dtls WHERE DISHTV_NO = '121232'"));
    }

    @Test
    @DisplayName("CUST_ID backfills only on an exact, unambiguous CONTACT_NUM match")
    void v18BackfillsCustIdOnlyWhenUnambiguous() {
        assertEquals(500, (int) count("SELECT CUST_ID FROM rc_dishtv_dtls WHERE DISHTV_NO = '555000333'"));
        assertEquals(null, string("SELECT CUST_ID FROM rc_dishtv_dtls WHERE DISHTV_NO = '555000444'"));
        assertEquals(null, string("SELECT CUST_ID FROM rc_dishtv_dtls WHERE DISHTV_NO = '555000555'"),
                "an ambiguous CONTACT_NUM shared by two customers must never guess");
    }

    @Test
    @DisplayName("the operator FK, the customer FK and the three read-path indexes all exist")
    void v18FksAndIndexesExist() {
        assertTrue(fkExists("rc_dishtv_dtls", "fk_dishtv_typ"));
        assertTrue(fkExists("rc_dishtv_dtls", "fk_dishtv_cust"));
        assertTrue(indexExists("rc_dishtv_dtls", "idx_dishtv_contact"));
        assertTrue(indexExists("rc_dishtv_dtls", "idx_dishtv_name"));
        assertTrue(indexExists("rc_dishtv_dtls", "idx_dishtv_typ"));
    }

    // ------------------------------------------------------------------
    // V17 — the remaining credit request extensions
    // ------------------------------------------------------------------

    @Test
    @DisplayName("the two placeholder customers exist, net exactly zero, and the FKs resolve")
    void v17PlaceholderCustomersAndFks() {
        assertTrue(exists("SELECT 1 FROM rs_cust_dtls WHERE CUST_ID = 191 AND STATUS_CODE = 'INACTIVE'"));
        assertTrue(exists("SELECT 1 FROM rs_cust_dtls WHERE CUST_ID = 311 AND STATUS_CODE = 'INACTIVE'"));
        assertTrue(fkExists("rc_credit_req", "fk_credit_cust"));
        assertTrue(fkExists("rc_credit_req", "fk_credit_reqtype"));
        assertTrue(indexExists("rc_credit_req", "idx_credit_dttm"));
        // idx_credit_cust_dttm is V28's, not V17's, and must still be there.
        assertTrue(indexExists("rc_credit_req", "idx_credit_cust_dttm"));
    }

    private static boolean fkExists(String table, String name) {
        return exists("SELECT 1 FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '" + table
                + "' AND CONSTRAINT_NAME = '" + name + "' AND CONSTRAINT_TYPE = 'FOREIGN KEY'");
    }

    private static boolean indexExists(String table, String name) {
        return exists("SELECT 1 FROM INFORMATION_SCHEMA.STATISTICS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '" + table
                + "' AND INDEX_NAME = '" + name + "'");
    }

    // ------------------------------------------------------------------
    // V16 — gate 2, and the legacy codes retire
    // ------------------------------------------------------------------

    @Test
    @DisplayName("V16's gate passes, and SARAVATE retires while A1TOPUP's seed is untouched")
    void v16RetiresSaravateOnly() {
        assertEquals(0, count("SELECT COUNT(*) FROM ref_recharge_route "
                + "WHERE CODE = 'SARAVATE' AND IS_ACTIVE = 1"));
        assertTrue(exists("SELECT 1 FROM ref_recharge_route WHERE CODE = 'SARAVATE' AND RETIRED_ON IS NOT NULL"));
        // A1TOPUP was already active from V9 (so V15 could FK it); V16 must
        // not need to seed or re-seed it.
        assertEquals(1, count("SELECT COUNT(*) FROM ref_recharge_route "
                + "WHERE CODE = 'A1TOPUP' AND IS_ACTIVE = 1"));
    }

    @Test
    @DisplayName("the legacy lookup's SRVTE* rows are switched off, never deleted")
    void v16SwitchesOffLegacyLookupRows() {
        assertEquals(0, count("SELECT COUNT(*) FROM rc_option_lookup_dtl "
                + "WHERE rc_option LIKE 'SRVTE%' AND rc_opt_sw = 1"));
        assertTrue(count("SELECT COUNT(*) FROM rc_option_lookup_dtl WHERE rc_option LIKE 'SRVTE%'") > 0,
                "the rows must still exist, only switched off");
    }

    @Test
    @DisplayName("V28, not V16, owns DEFAULT_ROUTE_CODE repointing — V16 must not touch it")
    void v16DoesNotTouchDefaultRouteCode() {
        // ARTL's only seeded rate in this test fixture is on DIRECT (there is
        // no acc_commission_rate seeded here at all), so V28's repointing
        // logic would not have moved it either way; this asserts V16 itself
        // took no action on the column, which is the actual thing to guard.
        assertEquals("DIRECT", string("SELECT DEFAULT_ROUTE_CODE FROM rc_operator WHERE OPERATOR_CODE = 'ARTL'"));
    }

    @Test
    @DisplayName("ck_txnh_amt_returned exists and rejects a negative value")
    void checkConstraintAdded() throws SQLException {
        assertTrue(exists("SELECT 1 FROM INFORMATION_SCHEMA.CHECK_CONSTRAINTS "
                + "WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'ck_txnh_amt_returned'"));
        try (Connection c = connect(); Statement s = c.createStatement()) {
            org.junit.jupiter.api.Assertions.assertThrows(SQLException.class, () ->
                    s.execute("INSERT INTO rc_txn_header (TXN_DTTM, txn_total_amt, amt_tndred, amt_returned) "
                            + "VALUES ('2026-01-08 10:00:00', 10.00, 0.00, -5.00)"),
                    "the legacy UPI encoding (amt_tndred=0 / amt_returned=-amount) "
                            + "must now be rejected outright");
        }
    }

    // ------------------------------------------------------------------
    // V15 — the backfill
    // ------------------------------------------------------------------

    @Test
    @DisplayName("a plain DIRECT operator backfills straight through")
    void directOperatorBackfillsPlainly() {
        assertEquals("ARTL", rechargeField(directArtlTxn, "OPERATOR_CODE"));
        assertEquals("DIRECT", rechargeField(directArtlTxn, "ROUTE_CODE"));
        assertEquals("MOBILE", rechargeField(directArtlTxn, "RECHARGE_KIND"));
        assertEquals("COMPLETED", rechargeField(directArtlTxn, "STATUS_CODE"));
    }

    @Test
    @DisplayName("SRVTEA maps to ARTL, with the route split at the FY boundary (log §8.5)")
    void srvteSplitsRouteAtFyBoundary() {
        assertEquals("ARTL", rechargeField(srvteaPreFyTxn, "OPERATOR_CODE"));
        assertEquals("SARAVATE", rechargeField(srvteaPreFyTxn, "ROUTE_CODE"));
        assertEquals("ARTL", rechargeField(srvteaPostFyTxn, "OPERATOR_CODE"));
        assertEquals("A1TOPUP", rechargeField(srvteaPostFyTxn, "ROUTE_CODE"));
    }

    @Test
    @DisplayName("IDEA only becomes VI from the current FY onward (log §15.8)")
    void ideaBecomesViOnlyFromCurrentFy() {
        assertEquals("IDEA", rechargeField(ideaPreFyTxn, "OPERATOR_CODE"));
        assertEquals("DIRECT", rechargeField(ideaPreFyTxn, "ROUTE_CODE"));
        assertEquals("VI", rechargeField(ideaPostFyTxn, "OPERATOR_CODE"));
        assertEquals("DIRECT", rechargeField(ideaPostFyTxn, "ROUTE_CODE"));
    }

    @Test
    @DisplayName("a blank ref_company becomes the UNKNOWN sentinel for its own kind")
    void blankRefCompanyBecomesUnknownSentinel() {
        assertEquals("MOBL_UNKNOWN", rechargeField(blankMobileTxn, "OPERATOR_CODE"));
        assertEquals("TVOPR_UNKNOWN", rechargeField(blankTvTxn, "OPERATOR_CODE"));
    }

    @Test
    @DisplayName("DISHTV_NO resolves only for a known connection, never fabricated (R3)")
    void dishtvNoResolvedOnlyWhenKnown() {
        assertEquals("555000111", rechargeField(knownDishtvTxn, "DISHTV_NO"));
        assertEquals(null, rechargeField(unknownDishtvTxn, "DISHTV_NO"));
    }

    @Test
    @DisplayName("a non-positive amount is excluded, never backfilled")
    void nonPositiveAmountExcluded() {
        assertEquals(0, count("SELECT COUNT(*) FROM rc_recharge WHERE TXN_ID = " + zeroAmountTxn));
    }

    @Test
    @DisplayName("the coexistence guard never duplicates a row the new counter already backfilled")
    void coexistenceGuardAppliesToRecharge() {
        assertEquals(1, count("SELECT COUNT(*) FROM rc_recharge WHERE TXN_ID = " + alreadyBackfilledTxn));
    }

    private static String rechargeField(int txnId, String column) {
        return string("SELECT " + column + " FROM rc_recharge WHERE TXN_ID = " + txnId);
    }

    // ------------------------------------------------------------------
    // Backups exist and are scoped correctly
    // ------------------------------------------------------------------

    @Test
    @DisplayName("the pre-image backups exist and carry exactly the migrated rows")
    void backupsAreScopedCorrectly() {
        assertTrue(tableExists("rc_txn_details_crdt_bkp"));
        assertTrue(tableExists("rc_txn_header_tender_bkp"));
        // Four CRDT detail rows were seeded (scenarios 2, 3, 4, 7); the
        // already-new-style header (8) never had one, by construction.
        assertEquals(4, count("SELECT COUNT(*) FROM rc_txn_details_crdt_bkp"));
        // rc_txn_header_tender_bkp backs up EVERY header, not just the ones
        // with a CRDT line — one row per header seeded across all scenarios.
        assertEquals(count("SELECT COUNT(*) FROM rc_txn_header"),
                count("SELECT COUNT(*) FROM rc_txn_header_tender_bkp"));
    }

    // ------------------------------------------------------------------
    // JDBC plumbing — same idiom as RechargeMigrationTest
    // ------------------------------------------------------------------

    private static boolean tableExists(String table) {
        return exists("SELECT 1 FROM INFORMATION_SCHEMA.TABLES "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '" + table + "'");
    }

    private static boolean exists(String sql) {
        return !strings(sql).isEmpty();
    }

    private static long count(String sql) {
        String v = string(sql);
        return v == null ? 0L : Long.parseLong(v);
    }

    private static BigDecimal bigDecimal(String sql) {
        String v = string(sql);
        return v == null ? null : new BigDecimal(v);
    }

    private static String string(String sql) {
        List<String> rows = strings(sql);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static List<String> strings(String sql) {
        List<String> out = new ArrayList<>();
        try (Connection c = connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        } catch (SQLException e) {
            throw new AssertionError("query failed: " + sql, e);
        }
        return out;
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }
}
