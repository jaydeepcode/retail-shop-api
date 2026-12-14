package com.mangle.retailshopapp.accounting;

import com.mangle.retailshopapp.migration.PreCutoverMigrations;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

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
        // Raised 39 -> 42 for the free BONUS_TOPUP tests below: V42 relaxes
        // ck_fbatch_pos so COST_PAID may be 0. V40/V41 are inert here (a bank
        // seed and a customer-details backfill, neither of which this file's
        // assertions touch).
        registry.add("spring.flyway.target", () -> "42");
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
        // FLOAT_RJIO / RJIO+DIRECT is seeded too (V25, 3.000000%) - remove it to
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

    // ==================================================================
    // costPaid = 0 — a 100%-bonus top-up: face moves, no cash does
    // ==================================================================
    //
    // The operator credited face for a sale incentive and no real cash left
    // any account. requireBonusRatioPlausible's own division
    // (amount/costPaid) would throw on this before V42: ck_fbatch_pos
    // (CHECK FACE_ADDED > 0 AND COST_PAID > 0, V24) refused the row outright
    // at the database, found running the first version of these tests.

    @Test
    @DisplayName("⚠ costPaid=0 washes through FLOAT_FACE_ADJUSTMENT, not the float or source")
    void freeBonusTopupPostsWashLegs() {
        VoucherResponse posted = service.postPurchase(
                new PurchaseRequest(TODAY, "FLOAT_RJIO", new BigDecimal("10000.00"),
                        "CASH_RECHARGE", BigDecimal.ZERO, BigDecimal.ZERO, "IMPS-FREE-1",
                        "operator credited full face as a sale incentive, no cash paid"),
                "key-topup-free", NO_STAFF);

        assertEquals(2, posted.legs().size());
        List<VoucherResponse.Leg> washLegs = posted.legs().stream()
                .filter(l -> l.accountCode().equals(LedgerCloseService.FLOAT_FACE_ADJUSTMENT))
                .toList();
        assertEquals(2, washLegs.size());
        assertEquals(1, washLegs.stream()
                .filter(l -> l.dr().compareTo(new BigDecimal("10000.00")) == 0).count());
        assertEquals(1, washLegs.stream()
                .filter(l -> l.cr().compareTo(new BigDecimal("10000.00")) == 0).count());

        // No cash left source and no cost basis entered the float — this is
        // the whole point of the substitution.
        assertEquals(BigDecimal.ZERO.setScale(2), balanceOf("FLOAT_RJIO"));
        assertEquals(BigDecimal.ZERO.setScale(2), balanceOf("CASH_RECHARGE"));
        assertEquals(BigDecimal.ZERO.setScale(2),
                balanceOf(LedgerCloseService.FLOAT_FACE_ADJUSTMENT),
                "a wash account nets to zero by construction");

        assertEquals(new BigDecimal("10000.00"), jdbc.queryForObject(
                "SELECT FACE_DELTA FROM acc_float_movement WHERE VOUCHER_ID = ?",
                BigDecimal.class, posted.voucherId()));
        assertEquals(new BigDecimal("0.00"), jdbc.queryForObject(
                "SELECT COST_DELTA FROM acc_float_movement WHERE VOUCHER_ID = ?",
                BigDecimal.class, posted.voucherId()));
        assertEquals("TOPUP", jdbc.queryForObject(
                "SELECT MOVEMENT_TYPE FROM acc_float_movement WHERE VOUCHER_ID = ?",
                String.class, posted.voucherId()));
    }

    @Test
    @DisplayName("⚠ a free top-up drops WA, the ratio a sale reads next (§3.4)")
    void freeTopupDropsTheWeightedAverageASaleReads() {
        // A prior top-up at parity, so WA on this float starts at 1.0.
        service.postPurchase(new PurchaseRequest(TODAY, "FLOAT_RJIO", new BigDecimal("10000.00"),
                        "CASH_RECHARGE", BigDecimal.ZERO, new BigDecimal("10000.00"), null,
                        "no bonus on this one"),
                "key-topup-parity", NO_STAFF);
        assertEquals(0, BigDecimal.ONE.compareTo(jdbc.queryForObject(
                "SELECT SUM(COST_DELTA) / NULLIF(SUM(FACE_DELTA), 0) "
                        + "FROM acc_float_movement WHERE ACCOUNT_CODE = 'FLOAT_RJIO'",
                BigDecimal.class)));

        // A 100%-bonus top-up doubles the face with no added cost: the next
        // sale off this float reads a WA of 0.5, not 1.0, and recognises more
        // margin accordingly — the live formula doing its job, with no
        // special case written for this direction (unlike FACE_ADJUSTMENT's
        // deliberate WA-preservation for the opposite one, log §26).
        service.postPurchase(new PurchaseRequest(TODAY, "FLOAT_RJIO", new BigDecimal("10000.00"),
                        "CASH_RECHARGE", BigDecimal.ZERO, BigDecimal.ZERO, null,
                        "operator sale incentive, no cash paid"),
                "key-topup-free-wa", NO_STAFF);

        BigDecimal wa = jdbc.queryForObject(
                "SELECT SUM(COST_DELTA) / NULLIF(SUM(FACE_DELTA), 0) "
                        + "FROM acc_float_movement WHERE ACCOUNT_CODE = 'FLOAT_RJIO'",
                BigDecimal.class);
        assertEquals(0, new BigDecimal("0.5000").compareTo(wa.setScale(4, RoundingMode.HALF_UP)));
    }

    @Test
    @DisplayName("422: costPaid=0 with no narration")
    void freeBonusTopupNeedsANarration() {
        LedgerPostingException refused = assertThrows(LedgerPostingException.class,
                () -> service.postPurchase(new PurchaseRequest(TODAY, "FLOAT_VI",
                                new BigDecimal("5000.00"), "CASH_RECHARGE", BigDecimal.ZERO,
                                BigDecimal.ZERO, null, null),
                        "key-topup-free-no-note", NO_STAFF));
        assertTrue(refused.getMessage().contains("costPaid is 0"), refused.getMessage());
        assertTrue(refused.getMessage().contains("narration"), refused.getMessage());

        // ⚠ Refused means refused: nothing posted, not even the wash/batch rows.
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM acc_voucher", Integer.class));
    }

    @Test
    @DisplayName("422: a negative costPaid is still refused")
    void negativeCostPaidIsRefused() {
        LedgerPostingException refused = assertThrows(LedgerPostingException.class,
                () -> service.postPurchase(new PurchaseRequest(TODAY, "FLOAT_ARTL",
                                new BigDecimal("1000.00"), "CASH_RECHARGE", BigDecimal.ZERO,
                                new BigDecimal("-100.00"), null, "typo'd a minus sign"),
                        "key-negative-cost", NO_STAFF));
        assertTrue(refused.getMessage().contains("costPaid cannot be negative"),
                refused.getMessage());
    }

    @Test
    @DisplayName("a TXN_RATE wallet (A1Topup) is unaffected: costPaid=0 is the ordinary "
            + "mismatch refusal")
    void txnRateWalletCostPaidZeroIsOrdinaryMismatch() {
        // FLOAT_A1TOPUP never became BONUS_TOPUP (V37 leaves it TXN_RATE), so
        // costPaid=0 never reaches the wash-pair substitution at all — it is
        // refused by the ordinary "cost equals face at parity" rule, same as
        // any other costPaid that is not exactly amount.
        LedgerPostingException refused = assertThrows(LedgerPostingException.class,
                () -> service.postPurchase(new PurchaseRequest(TODAY, "FLOAT_A1TOPUP",
                                new BigDecimal("100.00"), "CASH_RECHARGE", BigDecimal.ZERO,
                                BigDecimal.ZERO, null, null),
                        "key-a1-zero-cost", NO_STAFF));
        assertTrue(refused.getMessage().contains("costPaid (0.00) differs from amount (100.00)"),
                refused.getMessage());
        assertTrue(refused.getMessage().contains("TXN_RATE"), refused.getMessage());
    }

    /** Through V26's view, which is what every report reads. */
    private BigDecimal balanceOf(String code) {
        return jdbc.queryForObject(
                "SELECT BALANCE FROM acc_account_balance WHERE ACCOUNT_CODE = ?",
                BigDecimal.class, code);
    }
}
