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
 * V45 applied to a production-shaped database.
 *
 * <p>Built on {@code VendorGatewaySchemaMigrationTest}'s pattern (V44), target
 * bumped to 45. What is worth testing: a {@code BALANCE_PROBE} row with no
 * {@code RECHARGE_ID} can now actually be inserted (V44 made that impossible —
 * found building §7 step 6), and {@code ck_vcl_recharge_required} still
 * refuses a {@code SUBMIT}/{@code STATUS_POLL} row missing one.
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("V45 applied to a production-shaped database")
class VendorCallLogBalanceProbeMigrationTest {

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
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("45"))
                .outOfOrder(false)
                .load()
                .migrate();
    }

    @Test
    @DisplayName("V45 follows V44, and nothing from the cutover set appears")
    void appliedVersions() {
        assertEquals(List.of("9", "10", "11", "12", "20", "21", "22", "23", "24",
                        "25", "26", "27", "28", "29", "30", "31", "32", "33", "34",
                        "35", "36", "37", "38", "39", "40", "41", "42", "43", "44", "45"),
                strings("SELECT version FROM flyway_schema_history "
                        + "WHERE success = 1 AND type = 'SQL' ORDER BY installed_rank"),
                "V13-V19 must never appear here");
    }

    @Nested
    @DisplayName("rc_vendor_call_log.RECHARGE_ID")
    class RechargeIdNullability {

        @Test
        @DisplayName("a BALANCE_PROBE row with no RECHARGE_ID now inserts cleanly")
        void balanceProbeInsertsWithNoRecharge() {
            exec("INSERT INTO rc_vendor_call_log (VENDOR_CODE, CALL_TYPE, REQUESTED_AT, OUTCOME) "
                    + "VALUES ('A1TOPUP_API', 'BALANCE_PROBE', '2026-12-24 10:00:00', 'SUCCESS')");

            assertTrue(exists("SELECT 1 FROM rc_vendor_call_log "
                    + "WHERE CALL_TYPE = 'BALANCE_PROBE' AND RECHARGE_ID IS NULL"));
        }

        @Test
        @DisplayName("⚠ ck_vcl_recharge_required still refuses a SUBMIT row with no RECHARGE_ID")
        void submitStillRequiresARecharge() {
            SQLException e = assertThrows(SQLException.class, () -> execRaw(
                    "INSERT INTO rc_vendor_call_log (VENDOR_CODE, CALL_TYPE, REQUESTED_AT, OUTCOME) "
                            + "VALUES ('A1TOPUP_API', 'SUBMIT', '2026-12-24 10:00:00', 'SUCCESS')"));
            assertTrue(e.getMessage().toLowerCase().contains("constraint"));
        }

        @Test
        @DisplayName("⚠ ck_vcl_recharge_required still refuses a STATUS_POLL row with no RECHARGE_ID")
        void statusPollStillRequiresARecharge() {
            SQLException e = assertThrows(SQLException.class, () -> execRaw(
                    "INSERT INTO rc_vendor_call_log (VENDOR_CODE, CALL_TYPE, REQUESTED_AT, OUTCOME) "
                            + "VALUES ('A1TOPUP_API', 'STATUS_POLL', '2026-12-24 10:00:00', 'SUCCESS')"));
            assertTrue(e.getMessage().toLowerCase().contains("constraint"));
        }
    }

    // ------------------------------------------------------------------
    // Helpers, as in the other migration tests
    // ------------------------------------------------------------------

    private static void exec(String sql) {
        try {
            execRaw(sql);
        } catch (SQLException e) {
            throw new AssertionError("statement failed: " + sql, e);
        }
    }

    private static void execRaw(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.executeUpdate(sql);
        }
    }

    private static boolean exists(String sql) {
        return !strings(sql).isEmpty();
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
