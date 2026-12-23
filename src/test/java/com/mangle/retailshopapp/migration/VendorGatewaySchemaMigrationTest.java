package com.mangle.retailshopapp.migration;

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
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V44 applied to a production-shaped database.
 *
 * <p>Built on {@code FatherBankHdfcIciciMigrationTest}'s pattern — a throwaway
 * MySQL 8.0.43 loaded from {@code db/legacy-baseline.sql} and baselined at 8.
 * Target 44, matching {@code spring.flyway.target}.
 *
 * <p>Schema only (design-vendor-gateway.md §7 step 2): {@code rc_vendor},
 * {@code rc_vendor_operator_map}, {@code rc_vendor_call_log}, and
 * {@code rc_recharge}'s three new columns. No {@code rc_vendor_operator_map}
 * rows are seeded yet — see the note at the top of {@code V44}'s own file for
 * why guessing A1Topup's vendor codes for Tata Sky/Videocon/Big TV/BSNL would
 * cost a second migration to undo.
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("V44 applied to a production-shaped database")
class VendorGatewaySchemaMigrationTest {

    @Container
    @SuppressWarnings("resource")
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.43")
            .withDatabaseName("recharge")
            .withCommand("--log-bin-trust-function-creators=1")
            .withInitScript("db/legacy-baseline.sql");

    @BeforeAll
    static void migrate() {
        Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations(PreCutoverMigrations.location())
                .baselineOnMigrate(true)
                .baselineVersion("8")
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("44"))
                .outOfOrder(false)
                .load()
                .migrate();
    }

    @Test
    @DisplayName("V44 follows V43, and nothing from the cutover set appears")
    void appliedVersions() {
        assertEquals(List.of("9", "10", "11", "12", "20", "21", "22", "23", "24",
                        "25", "26", "27", "28", "29", "30", "31", "32", "33", "34",
                        "35", "36", "37", "38", "39", "40", "41", "42", "43", "44"),
                strings("SELECT version FROM flyway_schema_history "
                        + "WHERE success = 1 AND type = 'SQL' ORDER BY installed_rank"),
                "V13-V19 must never appear here");
    }

    @Nested
    @DisplayName("rc_vendor")
    class Vendor {

        @Test
        @DisplayName("seeded with exactly one row, A1Topup, poll-only by this integration's choice")
        void seededRow() {
            assertEquals(1, count("SELECT COUNT(*) FROM rc_vendor"));
            assertTrue(exists("SELECT 1 FROM rc_vendor WHERE VENDOR_CODE = 'A1TOPUP_API' "
                    + "AND ROUTE_CODE = 'A1TOPUP' AND AUTH_TYPE = 'TOKEN_PARAM' "
                    + "AND SUPPORTS_WEBHOOK = FALSE AND SUPPORTS_POLL = TRUE AND IS_ACTIVE = TRUE"));
        }

        @Test
        @DisplayName("ROUTE_CODE foreign-keys ref_recharge_route")
        void routeForeignKey() {
            SQLException e = assertThrows(SQLException.class, () -> execRaw(
                    "INSERT INTO rc_vendor (VENDOR_CODE, ROUTE_CODE, DISPLAY_NAME, BASE_URL, "
                            + "AUTH_TYPE, CREDENTIAL_REF) VALUES "
                            + "('BOGUS', 'NO_SUCH_ROUTE', 'Bogus', 'https://bogus', "
                            + "'TOKEN_PARAM', 'bogus.token')"));
            assertTrue(e.getMessage().toLowerCase().contains("foreign key"));
        }

        @Test
        @DisplayName("AUTH_TYPE is checked against the two known schemes")
        void authTypeChecked() {
            SQLException e = assertThrows(SQLException.class, () -> execRaw(
                    "INSERT INTO rc_vendor (VENDOR_CODE, ROUTE_CODE, DISPLAY_NAME, BASE_URL, "
                            + "AUTH_TYPE, CREDENTIAL_REF) VALUES "
                            + "('BOGUS', 'A1TOPUP', 'Bogus', 'https://bogus', "
                            + "'NOT_A_SCHEME', 'bogus.token')"));
            assertTrue(e.getMessage().toLowerCase().contains("constraint"));
        }
    }

    @Nested
    @DisplayName("rc_vendor_operator_map")
    class VendorOperatorMap {

        @Test
        @DisplayName("exists, empty — the vendor codes are not guessed (see V44's own note)")
        void emptyForNow() {
            assertEquals(0, count("SELECT COUNT(*) FROM rc_vendor_operator_map"));
        }

        @Test
        @DisplayName("at most one row per (vendor, operator) pair")
        void uniqueVendorOperator() {
            exec("INSERT INTO rc_vendor_operator_map (VENDOR_CODE, OPERATOR_CODE, "
                    + "VENDOR_OPERATOR_CODE) VALUES ('A1TOPUP_API', 'BSNL', 'BR')");
            SQLException e = assertThrows(SQLException.class, () -> execRaw(
                    "INSERT INTO rc_vendor_operator_map (VENDOR_CODE, OPERATOR_CODE, "
                            + "VENDOR_OPERATOR_CODE) VALUES ('A1TOPUP_API', 'BSNL', 'BT')"));
            assertTrue(e.getMessage().toLowerCase().contains("duplicate"));
        }

        @Test
        @DisplayName("OPERATOR_CODE foreign-keys rc_operator, VENDOR_CODE foreign-keys rc_vendor")
        void foreignKeys() {
            SQLException badOperator = assertThrows(SQLException.class, () -> execRaw(
                    "INSERT INTO rc_vendor_operator_map (VENDOR_CODE, OPERATOR_CODE, "
                            + "VENDOR_OPERATOR_CODE) VALUES ('A1TOPUP_API', 'NOPE', 'X')"));
            assertTrue(badOperator.getMessage().toLowerCase().contains("foreign key"));

            SQLException badVendor = assertThrows(SQLException.class, () -> execRaw(
                    "INSERT INTO rc_vendor_operator_map (VENDOR_CODE, OPERATOR_CODE, "
                            + "VENDOR_OPERATOR_CODE) VALUES ('NOPE', 'BSNL', 'X')"));
            assertTrue(badVendor.getMessage().toLowerCase().contains("foreign key"));
        }
    }

    @Nested
    @DisplayName("rc_vendor_call_log")
    class VendorCallLog {

        @Test
        @DisplayName("records a real submit attempt against a real recharge row")
        void recordsACall() {
            long rechargeId = seedOneRecharge(90001);

            exec("INSERT INTO rc_vendor_call_log (RECHARGE_ID, VENDOR_CODE, CALL_TYPE, "
                    + "REQUESTED_AT, OUTCOME, RAW_RESPONSE, VENDOR_TXID) VALUES ("
                    + rechargeId + ", 'A1TOPUP_API', 'SUBMIT', '2026-12-23 10:00:00', "
                    + "'PENDING', '{\"status\":\"Pending\"}', 'TXN123')");

            assertTrue(exists("SELECT 1 FROM rc_vendor_call_log WHERE RECHARGE_ID = "
                    + rechargeId + " AND CALL_TYPE = 'SUBMIT' AND OUTCOME = 'PENDING' "
                    + "AND VENDOR_TXID = 'TXN123'"));
        }

        @Test
        @DisplayName("CALL_TYPE and OUTCOME are checked against their known vocabularies")
        void checksEnforced() {
            long rechargeId = seedOneRecharge(90002);

            SQLException badType = assertThrows(SQLException.class, () -> execRaw(
                    "INSERT INTO rc_vendor_call_log (RECHARGE_ID, VENDOR_CODE, CALL_TYPE, "
                            + "REQUESTED_AT, OUTCOME) VALUES (" + rechargeId
                            + ", 'A1TOPUP_API', 'NOT_A_TYPE', '2026-12-23 10:00:00', 'SUCCESS')"));
            assertTrue(badType.getMessage().toLowerCase().contains("constraint"));

            SQLException badOutcome = assertThrows(SQLException.class, () -> execRaw(
                    "INSERT INTO rc_vendor_call_log (RECHARGE_ID, VENDOR_CODE, CALL_TYPE, "
                            + "REQUESTED_AT, OUTCOME) VALUES (" + rechargeId
                            + ", 'A1TOPUP_API', 'SUBMIT', '2026-12-23 10:00:00', 'NOT_AN_OUTCOME')"));
            assertTrue(badOutcome.getMessage().toLowerCase().contains("constraint"));
        }

        @Test
        @DisplayName("RECHARGE_ID foreign-keys rc_recharge")
        void rechargeForeignKey() {
            SQLException e = assertThrows(SQLException.class, () -> execRaw(
                    "INSERT INTO rc_vendor_call_log (RECHARGE_ID, VENDOR_CODE, CALL_TYPE, "
                            + "REQUESTED_AT, OUTCOME) VALUES "
                            + "(999999999, 'A1TOPUP_API', 'SUBMIT', '2026-12-23 10:00:00', 'SUCCESS')"));
            assertTrue(e.getMessage().toLowerCase().contains("foreign key"));
        }
    }

    @Nested
    @DisplayName("rc_recharge's three new columns")
    class RcRechargeColumns {

        @Test
        @DisplayName("VENDOR_STATUS, VENDOR_MESSAGE, STATUS_CHECKED_AT are additive and nullable")
        void additiveAndNullable() {
            long rechargeId = seedOneRecharge(90003);

            // Every existing row has them NULL — nothing backfilled, nothing
            // changes meaning for a row no vendor ever touched.
            assertTrue(exists("SELECT 1 FROM rc_recharge WHERE RECHARGE_ID = " + rechargeId
                    + " AND VENDOR_STATUS IS NULL AND VENDOR_MESSAGE IS NULL "
                    + "AND STATUS_CHECKED_AT IS NULL"));

            exec("UPDATE rc_recharge SET VENDOR_STATUS = 'Pending', "
                    + "VENDOR_MESSAGE = 'Waiting on A1Topup', "
                    + "STATUS_CHECKED_AT = '2026-12-23 10:05:00' "
                    + "WHERE RECHARGE_ID = " + rechargeId);

            assertTrue(exists("SELECT 1 FROM rc_recharge WHERE RECHARGE_ID = " + rechargeId
                    + " AND VENDOR_STATUS = 'Pending' AND VENDOR_MESSAGE = 'Waiting on A1Topup' "
                    + "AND STATUS_CHECKED_AT = '2026-12-23 10:05:00'"));
        }
    }

    @Nested
    @DisplayName("The migration is re-runnable")
    class Behaviour {

        @Test
        @DisplayName("INSERT IGNORE on rc_vendor makes a re-run a no-op")
        void reRunIsANoOp() {
            exec("INSERT IGNORE INTO rc_vendor "
                    + "(VENDOR_CODE, ROUTE_CODE, DISPLAY_NAME, BASE_URL, AUTH_TYPE, "
                    + "CREDENTIAL_REF, SUPPORTS_WEBHOOK, SUPPORTS_POLL, IS_ACTIVE, NOTE) VALUES "
                    + "('A1TOPUP_API', 'A1TOPUP', 'A1Topup', 'https://business.a1topup.com', "
                    + "'TOKEN_PARAM', 'a1topup.api.token', FALSE, TRUE, TRUE, "
                    + "'A1Topup has a webhook; this integration does not use it.')");

            assertEquals(1, count("SELECT COUNT(*) FROM rc_vendor"));
        }
    }

    // ------------------------------------------------------------------
    // Helpers, as in the other migration tests
    // ------------------------------------------------------------------

    /**
     * rc_recharge's composite FK to rc_txn_details means a probe row needs a
     * basket and an item line first (same shape {@code RechargeCounterMigrationTest}
     * already uses). {@code txnId} must be distinct per call within this class —
     * the container is shared across all test methods, not reset between them.
     */
    private static long seedOneRecharge(int txnId) {
        exec("INSERT INTO rc_txn_header (TXN_ID, TXN_DTTM, txn_total_amt, amt_tndred, "
                + "amt_returned) VALUES (" + txnId + ", '2026-12-23 10:00:00', 100, 100, 0)");
        exec("INSERT INTO rc_txn_details (TXN_ID, TXN_FLG, AMOUNT) VALUES ("
                + txnId + ", 'MOBL', 100)");
        long seqNo = count("SELECT SEQ_NO FROM rc_txn_details WHERE TXN_ID = " + txnId);
        exec("INSERT INTO rc_recharge (RECHARGE_KIND, OPERATOR_CODE, ROUTE_CODE, "
                + "TARGET_NUMBER, AMOUNT, RECHARGE_DTTM, STATUS_CODE, TXN_ID, SEQ_NO) VALUES "
                + "('MOBILE', 'BSNL', 'A1TOPUP', '9800000000', 100, '2026-12-23 10:00:00', "
                + "'AWAITING_RECHARGE', " + txnId + ", " + seqNo + ")");
        return count("SELECT RECHARGE_ID FROM rc_recharge WHERE TXN_ID = " + txnId);
    }

    private static void exec(String sql) {
        try {
            execRaw(sql);
        } catch (SQLException e) {
            throw new AssertionError("statement failed: " + sql, e);
        }
    }

    /** Unwrapped, for {@code assertThrows(SQLException.class, ...)} callers. */
    private static void execRaw(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.executeUpdate(sql);
        }
    }

    private static boolean exists(String sql) {
        return !strings(sql).isEmpty();
    }

    private static long count(String sql) {
        List<String> rows = strings(sql);
        return rows.isEmpty() || rows.get(0) == null ? 0L : Long.parseLong(rows.get(0));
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
