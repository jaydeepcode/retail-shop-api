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
 * V39 applied to a production-shaped database.
 *
 * <p>Built on {@code FloatFaceAdjustmentMigrationTest}'s pattern — a throwaway
 * MySQL 8.0.43 loaded from {@code db/legacy-baseline.sql} and baselined at 8.
 * Target 39, matching {@code spring.flyway.target}.
 *
 * <p>Unlike {@code FLOAT_FACE_ADJUSTMENT} (V38), this account is meant to
 * carry a real, nonzero balance — so what is worth sealing here is a genuine
 * two-account JOURNAL (Dr LOSS_FLOAT_ADJUSTMENT / Cr a float), the shape
 * {@code LedgerCloseService.postFaceAdjustment}'s write-down leg actually
 * posts (log §26), not a same-account wash.
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("V39 applied to a production-shaped database")
class LossFloatAdjustmentMigrationTest {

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
                // 39, matching spring.flyway.target. V13-V19 are below it, still
                // excluded, and still do not exist as files, so the move cannot
                // admit them.
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("39"))
                .outOfOrder(false)
                .load()
                .migrate();
    }

    @Test
    @DisplayName("V39 follows V38, and nothing from the cutover set appears")
    void appliedVersions() {
        assertEquals(List.of("9", "10", "11", "12", "20", "21", "22", "23", "24",
                        "25", "26", "27", "28", "29", "30", "31", "32", "33", "34",
                        "35", "36", "37", "38", "39"),
                strings("SELECT version FROM flyway_schema_history "
                        + "WHERE success = 1 AND type = 'SQL' ORDER BY installed_rank"),
                "V13-V19 must never appear here");
    }

    @Nested
    @DisplayName("The account LedgerCloseService.postFaceAdjustment's write-down posts against")
    class TheAccount {

        @Test
        @DisplayName("an EXPENSE account alongside EXP_BANK_CHARGES/EXP_RCHG_LOSS, not the FLOAT group")
        void shape() {
            assertEquals(List.of("Loss on Float Adjustment|EXPENSE|RECHARGE|EXPENSE|0|0|0|635"),
                    strings("SELECT CONCAT_WS('|', DISPLAY_NAME, ACCOUNT_TYPE, BUSINESS_CODE, "
                            + "REPORT_GROUP, IS_RECONCILABLE, ALLOW_MANUAL, REQUIRES_PARTY, "
                            + "SORT_ORDER) FROM acc_account "
                            + "WHERE ACCOUNT_CODE = 'LOSS_FLOAT_ADJUSTMENT'"));

            assertTrue(exists("SELECT 1 FROM acc_account WHERE ACCOUNT_CODE = 'LOSS_FLOAT_ADJUSTMENT' "
                    + "AND FLOAT_PATTERN IS NULL AND OPERATOR_CODE IS NULL "
                    + "AND CASH_POOL IS NULL AND IS_POOL_PRIMARY = FALSE"));

            // Still exactly 5 FLOAT-report-group members and 4 real wallets —
            // this account is EXPENSE, not FLOAT, and does not join either count.
            assertEquals(5, count("SELECT COUNT(*) FROM acc_account WHERE REPORT_GROUP = 'FLOAT'"));
            assertEquals(4, count("SELECT COUNT(*) FROM acc_account "
                    + "WHERE FLOAT_PATTERN IS NOT NULL"));
        }

        @Test
        @DisplayName("V39 adds one row and changes none")
        void oneRowAndNothingElse() {
            // FloatFaceAdjustmentMigrationTest's gate asserts 34 at V38; V39 adds
            // this one account and nothing else.
            assertEquals(35, count("SELECT COUNT(*) FROM acc_account"));
            assertEquals(31, count("SELECT COUNT(*) FROM acc_account "
                    + "WHERE FLOAT_PATTERN IS NULL"));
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
                    + "SELECT 'LOSS_FLOAT_ADJUSTMENT' AS ACCOUNT_CODE, "
                    + "'Loss on Float Adjustment' AS DISPLAY_NAME, 'EXPENSE' AS ACCOUNT_TYPE, "
                    + "'RECHARGE' AS BUSINESS_CODE, 'EXPENSE' AS REPORT_GROUP, "
                    + "FALSE AS IS_RECONCILABLE, FALSE AS ALLOW_MANUAL, "
                    + "FALSE AS REQUIRES_PARTY, 635 AS SORT_ORDER) AS src "
                    + "WHERE NOT EXISTS (SELECT 1 FROM acc_account a "
                    + "WHERE a.ACCOUNT_CODE = 'LOSS_FLOAT_ADJUSTMENT')");

            assertEquals(1, count("SELECT COUNT(*) FROM acc_account "
                    + "WHERE ACCOUNT_CODE = 'LOSS_FLOAT_ADJUSTMENT'"));
        }

        @Test
        @DisplayName("⚠ a real Dr LOSS_FLOAT_ADJUSTMENT / Cr FLOAT_ARTL journal seals and balances")
        void writeDownVoucherSealsAndBalances() {
            // The real shape postFaceAdjustment's write-down leg posts: a real
            // debit here, a real credit on the float being corrected — unlike
            // V38's wash, this one actually moves the float's own GL balance.
            exec("INSERT INTO acc_voucher (VOUCHER_TYPE, VOUCHER_DATE, VOUCHER_DTTM, "
                    + "SOURCE_TYPE, NARRATION) VALUES ('JOURNAL', '2026-12-09', "
                    + "'2026-12-09 20:40:00', 'CASH_RECON', 'V39 test: float adjustment write-down')");
            long voucherId = count("SELECT VOUCHER_ID FROM acc_voucher "
                    + "WHERE NARRATION = 'V39 test: float adjustment write-down'");
            assertTrue(voucherId > 0, "the voucher was not written");

            exec("INSERT INTO acc_voucher_line (VOUCHER_ID, LINE_NO, ACCOUNT_CODE, "
                    + "DR_AMOUNT, CR_AMOUNT) VALUES (" + voucherId
                    + ", 1, 'LOSS_FLOAT_ADJUSTMENT', 5.00, 0.00)");
            exec("INSERT INTO acc_voucher_line (VOUCHER_ID, LINE_NO, ACCOUNT_CODE, "
                    + "DR_AMOUNT, CR_AMOUNT) VALUES (" + voucherId
                    + ", 2, 'FLOAT_ARTL', 0.00, 5.00)");

            exec("UPDATE acc_voucher SET SEALED_AT = '2026-12-09 20:40:05' "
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
