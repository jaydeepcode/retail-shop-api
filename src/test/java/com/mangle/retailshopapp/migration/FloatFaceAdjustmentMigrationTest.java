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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V38 applied to a production-shaped database.
 *
 * <p>Built on {@code SundryIncomeMigrationTest}'s pattern — a throwaway MySQL
 * 8.0.43 loaded from {@code db/legacy-baseline.sql} and baselined at 8. Target
 * 38, matching {@code spring.flyway.target}; the other migration tests pin 12,
 * 19, 27, 28, 30, 33 and 34, so each gate keeps asserting the state of its own
 * slice and V38 could not quietly change what any of them sees.
 *
 * <p>What is worth testing is not the row's spelling — {@code V38_assert}
 * refuses the migration itself if the row is wrong — but that the account can
 * actually carry the shape {@code LedgerCloseService.postFaceAdjustment} needs:
 * a real voucher whose two legs sit on the SAME account, sealed, netting to
 * zero (log §24/§25).
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("V38 applied to a production-shaped database")
class FloatFaceAdjustmentMigrationTest {

    @Container
    @SuppressWarnings("resource")
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.43")
            .withDatabaseName("recharge")
            // V23-V25's triggers are in this chain, and MySQL refuses
            // CREATE TRIGGER from a non-SUPER account while binary logging is on.
            .withCommand("--log-bin-trust-function-creators=1")
            .withInitScript("db/legacy-baseline.sql");

    @BeforeAll
    static void migrate() {
        Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations(PreCutoverMigrations.location())
                .baselineOnMigrate(true)
                .baselineVersion("8")
                // 38, matching spring.flyway.target. V13-V19 are below it, still
                // excluded, and still do not exist as files, so the move cannot
                // admit them.
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("38"))
                .outOfOrder(false)
                .load()
                .migrate();
    }

    @Test
    @DisplayName("V38 follows V37, and nothing from the cutover set appears")
    void appliedVersions() {
        assertEquals(List.of("9", "10", "11", "12", "20", "21", "22", "23", "24",
                        "25", "26", "27", "28", "29", "30", "31", "32", "33", "34",
                        "35", "36", "37", "38"),
                strings("SELECT version FROM flyway_schema_history "
                        + "WHERE success = 1 AND type = 'SQL' ORDER BY installed_rank"),
                "V13-V19 must never appear here");
    }

    @Nested
    @DisplayName("The account LedgerCloseService.postFaceAdjustment posts against")
    class TheAccount {

        @Test
        @DisplayName("shaped as the fifth FLOAT report-group member, not a wallet itself")
        void shape() {
            assertEquals(List.of("Float Face Adjustment|ASSET|RECHARGE|FLOAT|0|0|0|940"),
                    strings("SELECT CONCAT_WS('|', DISPLAY_NAME, ACCOUNT_TYPE, BUSINESS_CODE, "
                            + "REPORT_GROUP, IS_RECONCILABLE, ALLOW_MANUAL, REQUIRES_PARTY, "
                            + "SORT_ORDER) FROM acc_account "
                            + "WHERE ACCOUNT_CODE = 'FLOAT_FACE_ADJUSTMENT'"));

            // FLOAT_PATTERN NULL (it is not itself a wallet a recharge can sell
            // from) and OPERATOR_CODE NULL (it is shared across all four, log
            // §24/§25) are what ck_acct_float and the four-wallet count both
            // depend on staying this way.
            assertTrue(exists("SELECT 1 FROM acc_account WHERE ACCOUNT_CODE = 'FLOAT_FACE_ADJUSTMENT' "
                    + "AND FLOAT_PATTERN IS NULL AND OPERATOR_CODE IS NULL "
                    + "AND CASH_POOL IS NULL AND IS_POOL_PRIMARY = FALSE"));

            // Grouped with the floats on the balance sheet (REPORT_GROUP), but
            // not counted among them (FLOAT_PATTERN) — the four-wallet count
            // LedgerMigrationTest asserts through V27 must stay exactly 4.
            assertEquals(5, count("SELECT COUNT(*) FROM acc_account WHERE REPORT_GROUP = 'FLOAT'"));
            assertEquals(4, count("SELECT COUNT(*) FROM acc_account "
                    + "WHERE FLOAT_PATTERN IS NOT NULL"));
        }

        @Test
        @DisplayName("V38 adds one row and changes none")
        void oneRowAndNothingElse() {
            // SundryIncomeMigrationTest's gate asserts 33 at V34; V35-V37 add no
            // acc_account rows (structural columns, a FLOAT_PATTERN update).
            // 34 is that 33 plus this one.
            assertEquals(34, count("SELECT COUNT(*) FROM acc_account"));
            assertEquals(30, count("SELECT COUNT(*) FROM acc_account "
                    + "WHERE FLOAT_PATTERN IS NULL"));

            // The four wallets V37 touched are untouched by V38 — still exactly
            // FLOAT_ARTL/FLOAT_RJIO/FLOAT_VI as BONUS_TOPUP and FLOAT_A1TOPUP as
            // TXN_RATE, in V21's SORT_ORDER (900/910/920/930).
            assertEquals(List.of("BONUS_TOPUP", "BONUS_TOPUP", "BONUS_TOPUP", "TXN_RATE"),
                    strings("SELECT FLOAT_PATTERN FROM acc_account WHERE ACCOUNT_CODE IN "
                            + "('FLOAT_ARTL', 'FLOAT_A1TOPUP', 'FLOAT_VI', 'FLOAT_RJIO') "
                            + "ORDER BY SORT_ORDER"));
        }
    }

    @Nested
    @DisplayName("The migration is re-runnable and the row is usable")
    class Behaviour {

        @Test
        @DisplayName("the WHERE NOT EXISTS guard makes a re-run a no-op")
        void reRunIsANoOp() {
            exec("INSERT INTO acc_account (ACCOUNT_CODE, DISPLAY_NAME, ACCOUNT_TYPE, "
                    + "BUSINESS_CODE, REPORT_GROUP, IS_RECONCILABLE, ALLOW_MANUAL, "
                    + "REQUIRES_PARTY, SORT_ORDER) "
                    + "SELECT src.* FROM ("
                    + "SELECT 'FLOAT_FACE_ADJUSTMENT' AS ACCOUNT_CODE, "
                    + "'Float Face Adjustment' AS DISPLAY_NAME, 'ASSET' AS ACCOUNT_TYPE, "
                    + "'RECHARGE' AS BUSINESS_CODE, 'FLOAT' AS REPORT_GROUP, "
                    + "FALSE AS IS_RECONCILABLE, FALSE AS ALLOW_MANUAL, "
                    + "FALSE AS REQUIRES_PARTY, 940 AS SORT_ORDER) AS src "
                    + "WHERE NOT EXISTS (SELECT 1 FROM acc_account a "
                    + "WHERE a.ACCOUNT_CODE = 'FLOAT_FACE_ADJUSTMENT')");

            assertEquals(1, count("SELECT COUNT(*) FROM acc_account "
                    + "WHERE ACCOUNT_CODE = 'FLOAT_FACE_ADJUSTMENT'"));
        }

        @Test
        @DisplayName("⚠ a JOURNAL with both legs on this account seals and nets to zero")
        void washVoucherSealsAndNetsToZero() {
            // The real shape postFaceAdjustment posts: Dr/Cr the same account,
            // same amount. Worth sealing for real rather than asserting the row
            // exists, same reasoning as SundryIncomeMigrationTest's receipt test
            // — trigger 1's balance/two-leg rules fire on the seal, not the
            // insert, and are exactly what a same-account pair could fall foul
            // of if MySQL treated it as degenerate.
            exec("INSERT INTO acc_voucher (VOUCHER_TYPE, VOUCHER_DATE, VOUCHER_DTTM, "
                    + "SOURCE_TYPE, NARRATION) VALUES ('JOURNAL', '2026-12-07', "
                    + "'2026-12-07 20:40:00', 'CASH_RECON', 'V38 test: face adjustment wash')");
            long voucherId = count("SELECT VOUCHER_ID FROM acc_voucher "
                    + "WHERE NARRATION = 'V38 test: face adjustment wash'");
            assertTrue(voucherId > 0, "the voucher was not written");

            exec("INSERT INTO acc_voucher_line (VOUCHER_ID, LINE_NO, ACCOUNT_CODE, "
                    + "DR_AMOUNT, CR_AMOUNT) VALUES (" + voucherId
                    + ", 1, 'FLOAT_FACE_ADJUSTMENT', 60.00, 0.00)");
            exec("INSERT INTO acc_voucher_line (VOUCHER_ID, LINE_NO, ACCOUNT_CODE, "
                    + "DR_AMOUNT, CR_AMOUNT) VALUES (" + voucherId
                    + ", 2, 'FLOAT_FACE_ADJUSTMENT', 0.00, 60.00)");

            exec("UPDATE acc_voucher SET SEALED_AT = '2026-12-07 20:40:05' "
                    + "WHERE VOUCHER_ID = " + voucherId);

            assertTrue(exists("SELECT 1 FROM acc_voucher WHERE VOUCHER_ID = " + voucherId
                            + " AND SEALED_AT IS NOT NULL"),
                    "the seal is what proves trigger 1 accepted a same-account Dr/Cr pair");
            assertEquals(0L, count("SELECT CAST(SUM(DR_AMOUNT) - SUM(CR_AMOUNT) AS SIGNED) "
                    + "FROM acc_voucher_line WHERE ACCOUNT_CODE = 'FLOAT_FACE_ADJUSTMENT'"));
        }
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
