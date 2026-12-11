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
 * V40 applied to a production-shaped database.
 *
 * <p>Built on {@code LossFloatAdjustmentMigrationTest}'s pattern — a throwaway
 * MySQL 8.0.43 loaded from {@code db/legacy-baseline.sql} and baselined at 8.
 * Target 40, matching {@code spring.flyway.target}.
 *
 * <p>Unlike V38/V39's single new account, V40 adds two — both personal banks
 * with the same shape as the four already seeded in V21 (log §29).
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("V40 applied to a production-shaped database")
class FatherBankHdfcIciciMigrationTest {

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
                // 40, matching spring.flyway.target. V13-V19 are below it, still
                // excluded, and still do not exist as files, so the move cannot
                // admit them.
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("40"))
                .outOfOrder(false)
                .load()
                .migrate();
    }

    @Test
    @DisplayName("V40 follows V39, and nothing from the cutover set appears")
    void appliedVersions() {
        assertEquals(List.of("9", "10", "11", "12", "20", "21", "22", "23", "24",
                        "25", "26", "27", "28", "29", "30", "31", "32", "33", "34",
                        "35", "36", "37", "38", "39", "40"),
                strings("SELECT version FROM flyway_schema_history "
                        + "WHERE success = 1 AND type = 'SQL' ORDER BY installed_rank"),
                "V13-V19 must never appear here");
    }

    @Nested
    @DisplayName("The two new personal-bank accounts")
    class TheAccounts {

        @Test
        @DisplayName("same shape as BANK_FATHER/BANK_SELF/BANK_WIFE: ASSET/SHARED/CASH_AND_BANK, manual, no party")
        void shape() {
            assertEquals(List.of("Bank-Father (HDFC)|ASSET|SHARED|CASH_AND_BANK|1|1|0|156"),
                    strings("SELECT CONCAT_WS('|', DISPLAY_NAME, ACCOUNT_TYPE, BUSINESS_CODE, "
                            + "REPORT_GROUP, IS_RECONCILABLE, ALLOW_MANUAL, REQUIRES_PARTY, "
                            + "SORT_ORDER) FROM acc_account "
                            + "WHERE ACCOUNT_CODE = 'BANK_FATHER_HDFC'"));

            assertEquals(List.of("Bank-Father (ICICI)|ASSET|SHARED|CASH_AND_BANK|1|1|0|157"),
                    strings("SELECT CONCAT_WS('|', DISPLAY_NAME, ACCOUNT_TYPE, BUSINESS_CODE, "
                            + "REPORT_GROUP, IS_RECONCILABLE, ALLOW_MANUAL, REQUIRES_PARTY, "
                            + "SORT_ORDER) FROM acc_account "
                            + "WHERE ACCOUNT_CODE = 'BANK_FATHER_ICICI'"));

            assertTrue(exists("SELECT 1 FROM acc_account WHERE ACCOUNT_CODE = 'BANK_FATHER_HDFC' "
                    + "AND FLOAT_PATTERN IS NULL AND OPERATOR_CODE IS NULL "
                    + "AND CASH_POOL IS NULL AND IS_POOL_PRIMARY = FALSE"));
            assertTrue(exists("SELECT 1 FROM acc_account WHERE ACCOUNT_CODE = 'BANK_FATHER_ICICI' "
                    + "AND FLOAT_PATTERN IS NULL AND OPERATOR_CODE IS NULL "
                    + "AND CASH_POOL IS NULL AND IS_POOL_PRIMARY = FALSE"));

            // Six personal/shop banks (was four) plus UPI_CLEARING — the two new
            // ones join this group, not FLOAT or EXPENSE.
            assertEquals(7, count("SELECT COUNT(*) FROM acc_account "
                    + "WHERE REPORT_GROUP = 'CASH_AND_BANK' AND ACCOUNT_TYPE = 'ASSET' "
                    + "AND (ACCOUNT_CODE LIKE 'BANK_%' OR ACCOUNT_CODE = 'UPI_CLEARING')"));
        }

        @Test
        @DisplayName("V40 adds two rows and changes none")
        void twoRowsAndNothingElse() {
            // LossFloatAdjustmentMigrationTest's gate asserts 35 at V39; V40 adds
            // these two accounts and nothing else.
            assertEquals(37, count("SELECT COUNT(*) FROM acc_account"));
            assertEquals(33, count("SELECT COUNT(*) FROM acc_account "
                    + "WHERE FLOAT_PATTERN IS NULL"));
        }
    }

    @Nested
    @DisplayName("The migration is re-runnable and the rows are usable")
    class Behaviour {

        @Test
        @DisplayName("the WHERE NOT EXISTS guard makes a re-run a no-op")
        void reRunIsANoOp() {
            exec("INSERT INTO acc_account (ACCOUNT_CODE, DISPLAY_NAME, ACCOUNT_TYPE, "
                    + "BUSINESS_CODE, REPORT_GROUP, IS_RECONCILABLE, ALLOW_MANUAL, "
                    + "REQUIRES_PARTY, SORT_ORDER) "
                    + "SELECT src.* FROM ("
                    + "SELECT 'BANK_FATHER_HDFC' AS ACCOUNT_CODE, "
                    + "'Bank-Father (HDFC)' AS DISPLAY_NAME, 'ASSET' AS ACCOUNT_TYPE, "
                    + "'SHARED' AS BUSINESS_CODE, 'CASH_AND_BANK' AS REPORT_GROUP, "
                    + "TRUE AS IS_RECONCILABLE, TRUE AS ALLOW_MANUAL, "
                    + "FALSE AS REQUIRES_PARTY, 156 AS SORT_ORDER) AS src "
                    + "WHERE NOT EXISTS (SELECT 1 FROM acc_account a "
                    + "WHERE a.ACCOUNT_CODE = 'BANK_FATHER_HDFC')");

            assertEquals(1, count("SELECT COUNT(*) FROM acc_account "
                    + "WHERE ACCOUNT_CODE = 'BANK_FATHER_HDFC'"));
        }

        @Test
        @DisplayName("⚠ a real Dr CASH_SAFE / Cr BANK_FATHER_HDFC journal seals and balances")
        void manualJournalSealsAndBalances() {
            // The shape a manual top-up-paid-from-HDFC posting would take —
            // exactly how BANK_FATHER/BANK_SELF/BANK_WIFE are already used from
            // the float screen's payer picker (ALLOW_MANUAL = TRUE on both legs).
            exec("INSERT INTO acc_voucher (VOUCHER_TYPE, VOUCHER_DATE, VOUCHER_DTTM, "
                    + "SOURCE_TYPE, NARRATION) VALUES ('CONTRA', '2026-12-11', "
                    + "'2026-12-11 09:00:00', 'CASH_RECON', 'V40 test: HDFC to safe')");
            long voucherId = count("SELECT VOUCHER_ID FROM acc_voucher "
                    + "WHERE NARRATION = 'V40 test: HDFC to safe'");
            assertTrue(voucherId > 0, "the voucher was not written");

            exec("INSERT INTO acc_voucher_line (VOUCHER_ID, LINE_NO, ACCOUNT_CODE, "
                    + "DR_AMOUNT, CR_AMOUNT) VALUES (" + voucherId
                    + ", 1, 'CASH_SAFE', 500.00, 0.00)");
            exec("INSERT INTO acc_voucher_line (VOUCHER_ID, LINE_NO, ACCOUNT_CODE, "
                    + "DR_AMOUNT, CR_AMOUNT) VALUES (" + voucherId
                    + ", 2, 'BANK_FATHER_HDFC', 0.00, 500.00)");

            exec("UPDATE acc_voucher SET SEALED_AT = '2026-12-11 09:00:05' "
                    + "WHERE VOUCHER_ID = " + voucherId);

            assertTrue(exists("SELECT 1 FROM acc_voucher WHERE VOUCHER_ID = " + voucherId
                            + " AND SEALED_AT IS NOT NULL"),
                    "the seal is what proves trigger 1 accepted the real two-account pair");
            assertEquals(0L, count("SELECT CAST(SUM(DR_AMOUNT) - SUM(CR_AMOUNT) AS SIGNED) "
                    + "FROM acc_voucher_line WHERE VOUCHER_ID = " + voucherId));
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
