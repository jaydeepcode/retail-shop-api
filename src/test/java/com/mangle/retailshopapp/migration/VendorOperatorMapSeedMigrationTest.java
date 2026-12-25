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
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V46 applied to a production-shaped database.
 *
 * <p>The five operators A1Topup actually supports — confirmed with the owner
 * 2026-12-24, closing design-vendor-gateway.md §12.2's open item. Big TV is
 * deliberately absent: A1Topup does not offer it at all, not a code this
 * session failed to find. Three more rows (ARTL/RJIO/VI) are seeded as
 * deliberately inert reference data, at the owner's own request — §9.3's
 * "Jio and Airtel stay fully manual" decision is NOT reopened by this file.
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("V46 applied to a production-shaped database")
class VendorOperatorMapSeedMigrationTest {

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
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("46"))
                .outOfOrder(false)
                .load()
                .migrate();
    }

    @Test
    @DisplayName("V46 follows V45, and nothing from the cutover set appears")
    void appliedVersions() {
        assertEquals(List.of("9", "10", "11", "12", "20", "21", "22", "23", "24",
                        "25", "26", "27", "28", "29", "30", "31", "32", "33", "34",
                        "35", "36", "37", "38", "39", "40", "41", "42", "43", "44", "45", "46"),
                strings("SELECT version FROM flyway_schema_history "
                        + "WHERE success = 1 AND type = 'SQL' ORDER BY installed_rank"),
                "V13-V19 must never appear here");
    }

    @Test
    @DisplayName("exactly eight rows: five live, three inert reference rows")
    void exactlyEightRows() {
        assertEquals(8, count("SELECT COUNT(*) FROM rc_vendor_operator_map"));
    }

    @Test
    @DisplayName("BSNL maps to BR (BSNL-STV), not BT (BSNL-TOPUP)")
    void bsnlIsStv() {
        assertTrue(exists("SELECT 1 FROM rc_vendor_operator_map "
                + "WHERE VENDOR_CODE = 'A1TOPUP_API' AND OPERATOR_CODE = 'BSNL' "
                + "AND VENDOR_OPERATOR_CODE = 'BR'"));
    }

    @Test
    @DisplayName("the four TV operators map to A1Topup's own codes")
    void tvOperatorsMapped() {
        assertTrue(exists(mapExists("DISHTV", "DTV")));
        assertTrue(exists(mapExists("AIRLTV", "ATV")));
        assertTrue(exists(mapExists("TATASKY", "TTV")));
        assertTrue(exists(mapExists("VIDCTV", "VTV")));
    }

    @Test
    @DisplayName("⚠ Big TV has no row - A1Topup does not offer it, not a gap left to fill later")
    void bigTvHasNoMapping() {
        assertFalse(exists("SELECT 1 FROM rc_vendor_operator_map WHERE OPERATOR_CODE = 'BIGTV'"));
    }

    @Test
    @DisplayName("ARTL/RJIO/VI are mapped too, as reference data - A for Airtel, RC for Jio, I for VI")
    void inertReferenceRowsSeeded() {
        assertTrue(exists(mapExists("ARTL", "A")));
        assertTrue(exists(mapExists("RJIO", "RC")));
        assertTrue(exists(mapExists("VI", "I")));
    }

    @Test
    @DisplayName("⚠ ARTL/RJIO/VI still default to DIRECT - §9.3 is not reopened by this file")
    void artlRjioViStillDefaultToDirect() {
        for (String operator : List.of("ARTL", "RJIO", "VI")) {
            assertTrue(exists("SELECT 1 FROM rc_operator WHERE OPERATOR_CODE = '" + operator
                    + "' AND DEFAULT_ROUTE_CODE = 'DIRECT'"), operator);
        }
        // And the reason their mapping rows are inert: no rc_vendor row
        // serves DIRECT at all, so RechargeGatewayService.eligibleVendor
        // never reaches these three regardless of what they map to.
        assertFalse(exists("SELECT 1 FROM rc_vendor WHERE ROUTE_CODE = 'DIRECT'"));
    }

    @Test
    @DisplayName("every circle code is NULL - the real sandbox never validated it, and there is no UI for one")
    void everyCircleCodeIsNull() {
        assertEquals(0L, count("SELECT COUNT(*) FROM rc_vendor_operator_map "
                + "WHERE VENDOR_CIRCLE_CODE IS NOT NULL"));
    }

    @Test
    @DisplayName("the migration is re-runnable")
    void reRunIsANoOp() {
        exec("INSERT IGNORE INTO rc_vendor_operator_map (VENDOR_CODE, OPERATOR_CODE, "
                + "VENDOR_OPERATOR_CODE) VALUES ('A1TOPUP_API', 'BSNL', 'BR')");

        assertEquals(8, count("SELECT COUNT(*) FROM rc_vendor_operator_map"));
    }

    private static String mapExists(String operatorCode, String vendorOperatorCode) {
        return "SELECT 1 FROM rc_vendor_operator_map WHERE VENDOR_CODE = 'A1TOPUP_API' "
                + "AND OPERATOR_CODE = '" + operatorCode + "' "
                + "AND VENDOR_OPERATOR_CODE = '" + vendorOperatorCode + "'";
    }

    // ------------------------------------------------------------------
    // Helpers, as in the other migration tests
    // ------------------------------------------------------------------

    private static void exec(String sql) {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.executeUpdate(sql);
        } catch (SQLException e) {
            throw new AssertionError("statement failed: " + sql, e);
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
