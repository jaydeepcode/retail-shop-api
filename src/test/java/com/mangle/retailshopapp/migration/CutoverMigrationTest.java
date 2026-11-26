package com.mangle.retailshopapp.migration;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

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
 * reacts to the DATA it finds, so this test seeds eight scenarios by hand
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
@DisplayName("V13 reacts correctly to eight hand-seeded legacy-data shapes")
class CutoverMigrationTest {

    @Container
    @SuppressWarnings("resource")
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.43")
            .withDatabaseName("recharge")
            .withCommand("--log-bin-trust-function-creators=1")
            .withInitScript("db/legacy-baseline.sql");

    /** The eight scenario headers, captured by name once seeded so tests can refer to them. */
    static int cashOnlyTxn;
    static int crdtRealCustomerTxn;
    static int upiBankPseudoTxn;
    static int mixedCashAndCreditTxn;
    static int orphanHeaderTxn;
    static int tenderInconsistentTxn;
    static int unpairableNonCashTxn;
    static int alreadyNewStyleTxn;

    static int realCustomerCreditReqId;
    static int bankPseudoCreditReqId;
    static int mixedCreditReqId;

    /** Matches V13-V19 by filename, however many of them exist as files today. */
    private static final Pattern CUTOVER_FILE = Pattern.compile("^V1[3-9]__.*\\.sql$");

    @BeforeAll
    static void migrateAndSeedAndMigrate() throws SQLException, IOException {
        // Phase 1: everything EXCEPT V13-V19, mirroring production's actual
        // current state — V9-V12 and V20-V34 are already applied there, and
        // V13-V19 do not exist yet. A fresh container cannot be capped at
        // "34 but skip 13-19" by `target` alone: with nothing applied yet,
        // Flyway simply walks every resolved migration up to the target in
        // ascending order, which would run V13 against EMPTY tables before
        // this test ever seeds its data — exactly what a first draft of this
        // test did, and the resulting failure ("Unknown column 'c.TXN_ID'")
        // was this test's bug, not V13's: a FRESH, single-pass migrate can
        // never reproduce the two-phase history a real database actually
        // has. Physically excluding the files is what makes phase 1 honest.
        Path phase1Dir = copyMigrationsExcludingCutoverFiles();
        Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("filesystem:" + phase1Dir)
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
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("14"))
                .outOfOrder(true)
                .load()
                .migrate();
    }

    private static Path copyMigrationsExcludingCutoverFiles() throws IOException {
        Path source = Path.of("src/main/resources/db/migration");
        Path dest = Files.createTempDirectory("cutover-migration-test-phase1");
        try (Stream<Path> files = Files.list(source)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                if (name.endsWith(".sql") && !CUTOVER_FILE.matcher(name).matches()) {
                    Files.copy(file, dest.resolve(name));
                }
            }
        }
        return dest;
    }

    /**
     * Eight headers, one per defect/behaviour class design-domain.md §6.3 and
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

    private static void insertDetail(Statement s, int txnId, String flg, String amount, String refNo)
            throws SQLException {
        s.execute("INSERT INTO rc_txn_details (TXN_ID, txn_flg, amount, reference_no, ref_company) "
                + "VALUES (" + txnId + ", '" + flg + "', " + amount + ", '" + refNo + "', ' ')");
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

    // ------------------------------------------------------------------
    // V14 — gate 1 passed, and the CHECK constraint is in place
    // ------------------------------------------------------------------

    @Test
    @DisplayName("V14's gate passes against this seeded data, and lands at v14")
    void v14GatePassed() {
        List<String> applied = strings("SELECT version FROM flyway_schema_history "
                + "WHERE success = 1 AND type = 'SQL' AND version IS NOT NULL "
                + "ORDER BY installed_rank");
        assertEquals(List.of("13", "14"), applied.subList(applied.size() - 2, applied.size()),
                "phase 2 should apply exactly V13 then V14, out of order, on top of phase 1's chain");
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
        assertEquals(8, count("SELECT COUNT(*) FROM rc_txn_header_tender_bkp"));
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
