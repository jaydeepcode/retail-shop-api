package com.mangle.retailshopapp.accounting;

import com.mangle.retailshopapp.migration.PreCutoverMigrations;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.mangle.retailshopapp.accounting.model.request.OpeningBalanceRequest;
import com.mangle.retailshopapp.accounting.model.response.OpeningBalancePreviewResponse;
import com.mangle.retailshopapp.accounting.model.response.VoucherResponse;
import com.mangle.retailshopapp.accounting.repo.AccFloatMovementRepository;
import com.mangle.retailshopapp.accounting.repo.AccReconciliationRepository;
import com.mangle.retailshopapp.config.ClockConfig;
import com.mangle.retailshopapp.settings.SettingService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Endpoint 18 end to end, against real MySQL — the go-live call this project's
 * own rule applies hardest to: "every defect was found by running the thing,
 * not by its tests" (next-session-s5.md), and this is the one call that cannot
 * be rehearsed twice for real.
 *
 * <p>Uses {@link PreCutoverMigrations}, same as every other pre-S6 test: V35
 * sits above the reserved V13-V19 block, but on a FRESH container nothing is
 * out of order yet, so a plain {@code classpath:db/migration} would sweep
 * through the cutover files too.
 */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({OpeningBalanceService.class, LedgerPostingService.class, SettingService.class,
         ClockConfig.class})
// ⚠ NOT_SUPPORTED, overriding @DataJpaTest's own default of wrapping every
// test in one transaction. With that default in effect, OpeningBalanceService's
// own @Transactional methods would PARTICIPATE in the test's already-open
// transaction (REQUIRED joins, it does not start a new one) rather than
// being the outermost boundary — which is exactly what preview()'s
// setRollbackOnly() needs to be, to roll back ONLY what it wrote rather than
// marking the whole test for rollback while every statement stays visible
// until the test itself ends. In a real request there is no enclosing
// transaction, so preview() already IS the outermost boundary; NOT_SUPPORTED
// is what makes this test match that reality instead of @DataJpaTest's
// convenience default.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
// ⚠ ORDERED, AND NOT FOR STYLE. acc_voucher's trigger 5 makes an OPENING
// voucher permanently undeletable (design-ledger.md §2.4 — "an OPENING
// voucher is never deletable at all"), which this test found by trying:
// cleanup's own DELETE FROM acc_voucher failed with "the opening balance
// voucher cannot be deleted". There can be at most one real open() EVER
// against this container, so every test that needs "already opened" state
// is consolidated into the one @Order(2) method, and every dry-run/validation
// test that needs a genuinely empty ledger runs at @Order(1), before it.
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("POST /accounts/opening-balances, end to end")
class OpeningBalanceServiceTest {

    @Container
    @SuppressWarnings("resource")
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.43")
            .withDatabaseName("recharge")
            .withCommand("--log-bin-trust-function-creators=1")
            .withInitScript("db/legacy-baseline.sql");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.baseline-on-migrate", () -> "true");
        registry.add("spring.flyway.baseline-version", () -> "8");
        registry.add("spring.flyway.target", () -> "35");
        registry.add("spring.flyway.out-of-order", () -> "false");
        registry.add("spring.flyway.locations", PreCutoverMigrations::location);
    }

    @Autowired
    private OpeningBalanceService service;

    @Autowired
    private AccReconciliationRepository reconciliations;

    @Autowired
    private AccFloatMovementRepository floatMovements;

    @Autowired
    private SettingService settings;

    private static final LocalDate TODAY = LocalDate.now();

    /**
     * {@code wt_purchase_details} is a pre-Flyway table
     * (local-dev/01-pre-flyway-remainder.sql), and {@code db/legacy-baseline.sql}'s
     * own scope note is explicit that it only carries "the eight tables V9-V12
     * reference" — water is not one of them, so no Flyway migration creates
     * it here either. Created once, by plain JDBC rather than inside a
     * per-test transaction: {@code CREATE TABLE} is DDL, which MySQL commits
     * implicitly, and issuing it inside the transaction Spring opens for each
     * {@code @BeforeEach}/{@code @Test} pair would commit that transaction out
     * from under Spring's own bookkeeping before the test ever runs.
     */
    @BeforeAll
    static void createWaterTable() throws Exception {
        try (var connection = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Statement s = connection.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS wt_purchase_details ("
                    + "ID INT NOT NULL AUTO_INCREMENT, CUST_ID INT NOT NULL, "
                    + "TRIP_DATE_TIME DATETIME NOT NULL, CREDIT_AMOUNT DECIMAL(10,2) NULL, "
                    + "DEPOSIT_AMOUNT DECIMAL(10,2) NULL, BALANCE_AMOUNT DECIMAL(10,2) NULL, "
                    + "CRE_BY VARCHAR(255) NOT NULL DEFAULT 'test', PRIMARY KEY (ID))");
        }
    }

    /**
     * ⚠ NEVER DELETES acc_voucher / acc_voucher_line / acc_reconciliation /
     * acc_float_movement. Measured while writing this test: cleanup's own
     * {@code DELETE FROM acc_voucher} failed with "the opening balance
     * voucher cannot be deleted" — trigger 5 refuses it unconditionally, by
     * design. Customer and water seed data have nothing to do with that
     * trigger and are safe to reset before every test; the ordering
     * guarantee above is what keeps the voucher-table tests correct instead.
     */
    @BeforeEach
    void cleanUpAndSeedCustomers() {
        exec("DELETE FROM rc_credit_req");
        exec("DELETE FROM wt_purchase_details");
        exec("DELETE FROM rs_cust_dtls");
        exec("DELETE FROM rc_user");

        exec("INSERT INTO rc_user (id, USER_NAME, PASSWORD, ROLES, ACCOUNT_STATUS) "
                + "VALUES (1, 'test-staff', 'x', 'ROLE_STAFF', 'ACTIVE')");

        exec("INSERT INTO rs_cust_dtls (CUST_ID, FIRST_NAME, LAST_NAME, CONTACT_NUM) "
                + "VALUES (500, 'Real', 'Debtor', '9000000000')");
        // A real debtor: one DBT of -300, one DPAM of +100, nets to -200 (owes 200).
        exec("INSERT INTO rc_credit_req (CUST_ID, CRED_DTTM, req_amt, req_type) "
                + "VALUES (500, '2026-01-01 10:00:00', -300.00, 'DBT')");
        exec("INSERT INTO rc_credit_req (CUST_ID, CRED_DTTM, req_amt, req_type) "
                + "VALUES (500, '2026-01-02 10:00:00', 100.00, 'DPAM')");

        exec("INSERT INTO rs_cust_dtls (CUST_ID, FIRST_NAME, LAST_NAME, CONTACT_NUM) "
                + "VALUES (501, 'Real', 'Advance', '9000000001')");
        // A real advance customer: nets to +50.
        exec("INSERT INTO rc_credit_req (CUST_ID, CRED_DTTM, req_amt, req_type) "
                + "VALUES (501, '2026-01-01 10:00:00', 50.00, 'DPAM')");

        // The bank pseudo-customer (V28 already seeds 269/323/409 into
        // credit.ledger.customers) must be excluded even though it nets to a
        // large DBT balance.
        exec("INSERT INTO rs_cust_dtls (CUST_ID, FIRST_NAME, LAST_NAME, CONTACT_NUM) "
                + "VALUES (269, 'Janata Sahakari', 'Bank', '0')");
        exec("INSERT INTO rc_credit_req (CUST_ID, CRED_DTTM, req_amt, req_type) "
                + "VALUES (269, '2026-01-01 10:00:00', -46766.00, 'DBT')");

        // A water customer who owes 320 (AR_WATER), from the cache — two
        // rows, only the LATEST one should be read.
        exec("INSERT INTO rs_cust_dtls (CUST_ID, FIRST_NAME, LAST_NAME, CONTACT_NUM) "
                + "VALUES (600, 'Water', 'Debtor', '9000000002')");
        exec("INSERT INTO wt_purchase_details (CUST_ID, TRIP_DATE_TIME, "
                + "CREDIT_AMOUNT, DEPOSIT_AMOUNT, BALANCE_AMOUNT) "
                + "VALUES (600, '2026-01-01 09:00:00', 0, 0, 999.00)");
        exec("INSERT INTO wt_purchase_details (CUST_ID, TRIP_DATE_TIME, "
                + "CREDIT_AMOUNT, DEPOSIT_AMOUNT, BALANCE_AMOUNT) "
                + "VALUES (600, '2026-01-02 09:00:00', 0, 0, 320.00)");
    }

    /**
     * Plain JDBC, auto-commit, deliberately bypassing the {@code EntityManager}.
     * With the test class itself {@code NOT_SUPPORTED}, there is no Spring-managed
     * transaction for a native query to run in, and that is the point — these
     * statements must commit immediately and for real, visible to whatever
     * {@link OpeningBalanceService}'s own separate, real transaction reads next.
     */
    private void exec(String sql) {
        try (var connection = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Statement s = connection.createStatement()) {
            s.execute(sql);
        } catch (Exception e) {
            throw new RuntimeException("seed statement failed: " + sql, e);
        }
    }

    private static Map<String, BigDecimal> validCounted() {
        return Map.of(
                "CASH_SAFE", new BigDecimal("18400.00"),
                "BANK_JANATA", new BigDecimal("52310.00"),
                "BANK_SELF", new BigDecimal("14200.00"),
                "BANK_WIFE", new BigDecimal("3100.00"),
                "BANK_FATHER", new BigDecimal("9000.00"),
                "FLOAT_ARTL", new BigDecimal("4200.00"),
                "FLOAT_RJIO", new BigDecimal("2600.00"),
                "FLOAT_VI", new BigDecimal("1500.00"),
                "FLOAT_A1TOPUP", new BigDecimal("11800.00"));
    }

    // ------------------------------------------------------------------
    // The dry run
    // ------------------------------------------------------------------

    @Test
    @Order(1)
    @DisplayName("a dry run computes the full journal and writes nothing")
    void dryRunWritesNothing() {
        OpeningBalanceRequest request = new OpeningBalanceRequest(TODAY, validCounted(), "test");

        OpeningBalancePreviewResponse preview = service.preview(request, 1);

        assertFalse(preview.voucher().replayed());
        assertTrue(preview.voucher().sealedAt() != null, "the draft really was sealed, then rolled back");

        // Nothing committed: a second preview sees an equally empty ledger.
        OpeningBalancePreviewResponse secondPreview = service.preview(request, 1);
        assertEquals(preview.voucher().legs().size(), secondPreview.voucher().legs().size());
        assertEquals(0, reconciliations.count());
        assertEquals(0, floatMovements.count());
        assertFalse(settings.isLedgerOpen());
    }

    @Test
    @Order(1)
    @DisplayName("the dry run's legs split AR/ADV by sign, exclude the bank pseudo-customer, "
            + "and read water from the balance_amount cache")
    void dryRunComputesCorrectLegs() {
        OpeningBalanceRequest request = new OpeningBalanceRequest(TODAY, validCounted(), null);

        OpeningBalancePreviewResponse preview = service.preview(request, 1);
        List<VoucherResponse.Leg> legs = preview.voucher().legs();

        assertTrue(legs.stream().anyMatch(l -> "AR_RECHARGE".equals(l.accountCode())
                        && Integer.valueOf(500).equals(l.partyCustId())
                        && l.dr().compareTo(new BigDecimal("200.00")) == 0),
                "customer 500 nets -200 (owes 200), which must be an AR_RECHARGE debit");

        assertTrue(legs.stream().anyMatch(l -> "ADV_RECHARGE".equals(l.accountCode())
                        && Integer.valueOf(501).equals(l.partyCustId())
                        && l.cr().compareTo(new BigDecimal("50.00")) == 0),
                "customer 501 nets +50 (an advance), which must be an ADV_RECHARGE credit");

        assertFalse(legs.stream().anyMatch(l -> Integer.valueOf(269).equals(l.partyCustId())),
                "the bank pseudo-customer must never appear on any leg");

        assertTrue(legs.stream().anyMatch(l -> "AR_WATER".equals(l.accountCode())
                        && Integer.valueOf(600).equals(l.partyCustId())
                        && l.dr().compareTo(new BigDecimal("320.00")) == 0),
                "customer 600's AR_WATER must be the LATEST balance_amount (320), not the older 999");

        BigDecimal totalDr = legs.stream().map(VoucherResponse.Leg::dr).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal totalCr = legs.stream().map(VoucherResponse.Leg::cr).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(0, totalDr.compareTo(totalCr), "the draft must balance: DR " + totalDr + " vs CR " + totalCr);
    }

    // ------------------------------------------------------------------
    // The real post
    // ------------------------------------------------------------------

    /**
     * ⚠ THE ONLY TEST THAT CALLS {@code open()} FOR REAL — see the class
     * comment. Every assertion that needs "already opened" state has to live
     * in this one method, in this one order, because the voucher it creates
     * can never be cleaned up afterward.
     */
    @Test
    @Order(2)
    @DisplayName("a real post writes everything, replays rather than duplicates, and refuses "
            + "a dry run afterward")
    void realPostWritesEverythingThenReplaysThenRefusesPreview() {
        OpeningBalanceRequest request = new OpeningBalanceRequest(TODAY, validCounted(), "go-live");

        VoucherResponse posted = service.open(request, 1);

        assertFalse(posted.replayed());
        assertTrue(posted.sealedAt() != null);
        assertTrue(settings.isLedgerOpen());
        assertEquals(TODAY.toString(), settings.findString(SettingService.LEDGER_OPENING_DATE).orElseThrow());

        // 13 reconcilable accounts: CASH_SAFE + 4 banks + 4 floats + 3 tills + UPI_CLEARING.
        assertEquals(13, reconciliations.count());
        assertEquals(0, reconciliations.findAll().stream()
                .filter(r -> r.getVarianceAmount().signum() != 0).count(),
                "every opening reconciliation must show zero variance");

        // One ADJUST movement per float, none of them a TOPUP.
        assertEquals(4, floatMovements.count());
        assertTrue(floatMovements.findAll().stream().allMatch(m -> "ADJUST".equals(m.getMovementType())));

        // A second real post is replayed, not duplicated.
        VoucherResponse second = service.open(request, 1);
        assertTrue(second.replayed());
        assertEquals(posted.voucherId(), second.voucherId());
        assertEquals(13, reconciliations.count(), "a replay must not write a second set of reconciliations");

        // A dry run against an already-opened ledger is refused, not silently recomputed.
        assertThrows(LedgerPostingException.class, () -> service.preview(request, 1));
    }

    // ------------------------------------------------------------------
    // Validation
    // ------------------------------------------------------------------

    @Test
    @Order(1)
    @DisplayName("a missing counted key is refused, naming what is missing")
    void missingCountedKeyRefused() {
        Map<String, BigDecimal> incomplete = new java.util.HashMap<>(validCounted());
        incomplete.remove("FLOAT_VI");
        OpeningBalanceRequest request = new OpeningBalanceRequest(TODAY, incomplete, null);

        LedgerPostingException ex = assertThrows(LedgerPostingException.class,
                () -> service.preview(request, 1));
        assertTrue(ex.getMessage().contains("FLOAT_VI"));
    }

    @Test
    @Order(1)
    @DisplayName("renaming a key to the spec's own FLOAT_JIO is refused — FLOAT_RJIO is what "
            + "the chart of accounts actually seeds")
    void unexpectedCountedKeyRefused() {
        Map<String, BigDecimal> withTypo = new java.util.HashMap<>(validCounted());
        withTypo.put("FLOAT_JIO", withTypo.remove("FLOAT_RJIO"));
        OpeningBalanceRequest request = new OpeningBalanceRequest(TODAY, withTypo, null);

        // The missing-key check runs first, so the message names FLOAT_RJIO
        // (now absent) rather than FLOAT_JIO (the unexpected one) — either
        // way the call is refused rather than silently accepted.
        LedgerPostingException ex = assertThrows(LedgerPostingException.class,
                () -> service.preview(request, 1));
        assertTrue(ex.getMessage().contains("FLOAT_RJIO"));
    }
}
