package com.mangle.retailshopapp.accounting;

import com.mangle.retailshopapp.migration.PreCutoverMigrations;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.mangle.retailshopapp.accounting.ManualVoucherService.ExpectedCostPaid;
import com.mangle.retailshopapp.accounting.model.request.PurchaseRequest;
import com.mangle.retailshopapp.accounting.model.response.VoucherResponse;
import com.mangle.retailshopapp.settings.SettingService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code postPurchase}'s cross-check of a {@code BONUS_TOPUP} top-up's implied
 * bonus ratio against {@code acc_commission_rate} — found worth adding live,
 * after a real {@code costPaid} of 100 typed for an intended 1000 (amount 1030)
 * posted with nothing to catch it.
 *
 * <p>A separate file from {@code ManualVoucherServiceTest} rather than a nested
 * class there, because that file deliberately pins {@code spring.flyway.target
 * = 34} — before V37 made {@code FLOAT_ARTL}/{@code FLOAT_VI}/{@code
 * FLOAT_RJIO} {@code BONUS_TOPUP} — and two of its own existing purchase tests
 * rely on that float still being {@code TXN_RATE} at that version. Bumping the
 * whole file's target would have meant rewriting tests this change has nothing
 * to do with. This file runs to the current cap instead, with its own
 * container.
 */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ManualVoucherService.class, LedgerPostingService.class,
        SettingService.class, ManualVoucherServiceBonusTopupTest.FixedClock.class})
@DisplayName("#19 POST /vouchers/purchases - the bonus-ratio cross-check")
class ManualVoucherServiceBonusTopupTest {

    @TestConfiguration
    static class FixedClock {
        @Bean
        Clock clock() {
            // Derived from today, not a pinned date: V25 seeds EFFECTIVE_FROM =
            // CURDATE(), and a pinned past clock would fall outside that row's
            // effective range (same reasoning as ManualVoucherServiceTest's own
            // FixedClock, and RechargeLedgerPostingsTest before it).
            return Clock.fixed(LocalDate.now().atTime(16, 20).atZone(ZoneId.systemDefault())
                    .toInstant(), ZoneId.systemDefault());
        }
    }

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
        registry.add("spring.jpa.properties.hibernate.dialect",
                () -> "org.hibernate.dialect.MySQLDialect");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.baseline-on-migrate", () -> "true");
        registry.add("spring.flyway.baseline-version", () -> "8");
        registry.add("spring.flyway.target", () -> "39");
        registry.add("spring.flyway.locations", () -> PreCutoverMigrations.location());
        registry.add("spring.flyway.out-of-order", () -> "false");
    }

    @Autowired
    private ManualVoucherService service;

    @Autowired
    private JdbcTemplate jdbc;

    private static final LocalDate TODAY = LocalDate.now();

    /** Same reasoning as ManualVoucherServiceTest's own NO_STAFF. */
    private static final Integer NO_STAFF = null;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM acc_float_movement");
        jdbc.update("DELETE FROM acc_float_batch");
        jdbc.update("DELETE FROM acc_voucher_line");
        jdbc.update("DELETE FROM acc_voucher WHERE REVERSES_VOUCHER_ID IS NOT NULL");
        jdbc.update("DELETE FROM acc_voucher");
    }

    @Test
    @DisplayName("matches the configured rate exactly: posts with no note at all")
    void matchingRatioNeedsNoNote() {
        // FLOAT_ARTL / ARTL+DIRECT is seeded at 3.000000% (V25) — 970 paid for
        // 1000 face implies 1000/970 - 1 = 3.0928%, under 0.1 points from the
        // configured 3%, well inside the 1-point threshold.
        VoucherResponse posted = service.postPurchase(
                new PurchaseRequest(TODAY, "FLOAT_ARTL", new BigDecimal("1000.00"),
                        "CASH_RECHARGE", BigDecimal.ZERO, new BigDecimal("970.00"), null, null),
                "key-matching-ratio", NO_STAFF);

        assertEquals("PURCHASE", posted.voucherType());
    }

    @Test
    @DisplayName("⚠ the real mistake this check exists for: 100 typed for an intended 1000 is refused")
    void wildlyOffRatioIsRefusedWithoutANote() {
        // The exact figures from the live session that found this gap:
        // amount 1030, costPaid 100 - implied bonus ~90.3%, nowhere near ARTL's
        // configured 3%.
        LedgerPostingException refused = assertThrows(LedgerPostingException.class,
                () -> service.postPurchase(
                        new PurchaseRequest(TODAY, "FLOAT_ARTL", new BigDecimal("1030.00"),
                                "CASH_RECHARGE", BigDecimal.ZERO, new BigDecimal("100.00"), null,
                                null),
                        "key-wild-ratio", NO_STAFF));

        assertTrue(refused.getMessage().contains("implies a bonus of"), refused.getMessage());
        // amount/costPaid - 1 = 1030.00/100.00 - 1 = 930.00%, not ARTL's configured 3%.
        assertTrue(refused.getMessage().contains("930.00"), refused.getMessage());
        assertTrue(refused.getMessage().contains("3.00"), refused.getMessage());
        assertTrue(refused.getMessage().contains("narration"), refused.getMessage());

        // ⚠ Refused means refused: nothing posted, not even the wash/batch rows.
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM acc_voucher", Integer.class));
    }

    @Test
    @DisplayName("the same wild ratio posts once a narration explains it")
    void wildlyOffRatioPostsWithANote() {
        VoucherResponse posted = service.postPurchase(
                new PurchaseRequest(TODAY, "FLOAT_ARTL", new BigDecimal("1030.00"),
                        "CASH_RECHARGE", BigDecimal.ZERO, new BigDecimal("100.00"), null,
                        "one-off promotional deal, confirmed with the distributor"),
                "key-wild-ratio-explained", NO_STAFF);

        assertEquals("PURCHASE", posted.voucherType());
        assertEquals(new BigDecimal("100.00"), jdbc.queryForObject(
                "SELECT COST_PAID FROM acc_float_batch WHERE TOPUP_VOUCHER_ID = ?",
                BigDecimal.class, posted.voucherId()));
    }

    @Test
    @DisplayName("an operator with no configured rate at all skips the check silently")
    void noConfiguredRateSkipsTheCheck() {
        // FLOAT_RJIO / RJIO+DIRECT is seeded too (V25, 2.500000%) - remove it to
        // simulate an operator this check has nothing to compare against. A
        // wildly-off ratio must still post, with no note, since there is no rate
        // on file to be wild relative to.
        jdbc.update("DELETE FROM acc_commission_rate WHERE OPERATOR_CODE = 'RJIO' "
                + "AND ROUTE_CODE = 'DIRECT'");

        VoucherResponse posted = service.postPurchase(
                new PurchaseRequest(TODAY, "FLOAT_RJIO", new BigDecimal("1030.00"),
                        "CASH_RECHARGE", BigDecimal.ZERO, new BigDecimal("100.00"), null, null),
                "key-no-rate-on-file", NO_STAFF);

        assertEquals("PURCHASE", posted.voucherType());
    }

    // ==================================================================
    // GET /vouchers/purchases/expected-cost
    // ==================================================================

    @Test
    @DisplayName("expectedCostPaid: matches postPurchase's own cross-check formula exactly")
    void expectedCostMatchesTheConfiguredRate() {
        ExpectedCostPaid expected = service.expectedCostPaid("FLOAT_ARTL",
                new BigDecimal("1000.00"), TODAY);

        assertEquals("FLOAT_ARTL", expected.floatAccountCode());
        assertEquals("ARTL", expected.operatorCode());
        assertEquals(0, new BigDecimal("3.000000").compareTo(expected.ratePct()),
                "ARTL/DIRECT's seeded rate (V25)");
        assertEquals(new BigDecimal("970.87"), expected.expectedCostPaid(),
                "1000.00 ÷ 1.03 = 970.87 — face = cost × (1 + rate), so recovering "
                        + "cost from face is the inverse, not amount x (1 - rate)");
    }

    @Test
    @DisplayName("an operator with no configured rate: operatorCode comes back, the rest is null")
    void expectedCostIsNullWhenNoRateIsConfigured() {
        jdbc.update("DELETE FROM acc_commission_rate WHERE OPERATOR_CODE = 'VI' "
                + "AND ROUTE_CODE = 'DIRECT'");

        ExpectedCostPaid expected = service.expectedCostPaid("FLOAT_VI",
                new BigDecimal("500.00"), TODAY);

        assertEquals("FLOAT_VI", expected.floatAccountCode());
        assertEquals("VI", expected.operatorCode());
        assertNull(expected.ratePct());
        assertNull(expected.expectedCostPaid());
    }

    @Test
    @DisplayName("a pooled float with no single operator: operatorCode is null too")
    void expectedCostIsAllNullForAFloatWithNoOperator() {
        // FLOAT_A1TOPUP answers to six operators (V21) and carries no
        // OPERATOR_CODE of its own - there is nothing to look up a rate by.
        ExpectedCostPaid expected = service.expectedCostPaid("FLOAT_A1TOPUP",
                new BigDecimal("500.00"), TODAY);

        assertEquals("FLOAT_A1TOPUP", expected.floatAccountCode());
        assertNull(expected.operatorCode());
        assertNull(expected.ratePct());
        assertNull(expected.expectedCostPaid());
    }

    @Test
    @DisplayName("422 on an account with no FLOAT_PATTERN at all")
    void expectedCostRefusesANonFloatAccount() {
        LedgerPostingException refused = assertThrows(LedgerPostingException.class,
                () -> service.expectedCostPaid("CASH_SAFE", new BigDecimal("500.00"), TODAY));

        assertTrue(refused.getMessage().contains("FLOAT_PATTERN"), refused.getMessage());
    }
}
