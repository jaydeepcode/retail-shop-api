package com.mangle.retailshopapp.recharge.service;

import com.mangle.retailshopapp.migration.PreCutoverMigrations;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.mangle.retailshopapp.accounting.LedgerCorrectionRules;
import com.mangle.retailshopapp.accounting.LedgerPostingException;
import com.mangle.retailshopapp.accounting.LedgerPostingService;
import com.mangle.retailshopapp.apierror.OwnerApprovalRequiredException;
import com.mangle.retailshopapp.config.ClockConfig;
import com.mangle.retailshopapp.recharge.domain.ServiceType;
import com.mangle.retailshopapp.recharge.service.RechargeSettlementService.RequestedRecharge;
import com.mangle.retailshopapp.recharge.service.RechargeSettlementService.RequestedTender;
import com.mangle.retailshopapp.settings.SettingService;
import com.mangle.retailshopapp.settlement.SettlementMethod;

import jakarta.persistence.EntityManager;

import java.time.LocalDate;
import java.time.LocalDateTime;

import com.mangle.retailshopapp.recharge.model.AccCommissionRate;
import com.mangle.retailshopapp.recharge.repo.AccCommissionRateWriteRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The rate correction journal, end to end against real MySQL
 * (next-session-rates-screen.md, backend scope 3 and scope 5's test list:
 * "the aggregate arithmetic, idempotency on replay, and that a zero-commission
 * interval... produces a non-zero correction once a real rate is learned").
 *
 * <p>Runs to the current cap (39, past V37) rather than S3's pinned 28 —
 * {@code RechargeSettlementServiceTest}'s own file stays at 28 because two of
 * its purchase tests rely on {@code FLOAT_ARTL} still being {@code TXN_RATE}
 * there; this file needs V37 live to prove the {@code BONUS_TOPUP} refusal,
 * the same reasoning {@code ManualVoucherServiceBonusTopupTest} gives for its
 * own separate container.
 */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({RechargeSettlementService.class, RechargeFulfilmentService.class,
        RechargeLedgerPostings.class, LedgerPostingService.class, LedgerCorrectionRules.class,
        CommissionRateAdminService.class, OwnerOnlyGate.class,
        OperatorConfigService.class, CustomerDirectoryService.class,
        CreditLedgerService.class, SettingService.class, ClockConfig.class})
@DisplayName("The rate correction journal, against MySQL")
class RateCorrectionTest {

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
        // V44 added three nullable rc_recharge columns RcRecharge now maps
        // unconditionally — any target below it fails every JPA insert with
        // "unknown column" (same failure mode V36's comment already named for
        // rc_dishtv_dtls). Bumped 39 -> 44 for that reason alone.
        registry.add("spring.flyway.target", () -> "44");
        registry.add("spring.flyway.locations", () -> PreCutoverMigrations.location());
        registry.add("spring.flyway.out-of-order", () -> "false");
    }

    @Autowired
    private RechargeSettlementService settlement;

    @Autowired
    private RechargeFulfilmentService fulfilment;

    @Autowired
    private CommissionRateAdminService rateAdmin;

    @Autowired
    private RechargeLedgerPostings ledgerPostings;

    @Autowired
    private AccCommissionRateWriteRepository rates;

    @Autowired
    private EntityManager em;

    private int staffUserId;

    private static final Authentication OWNER = new UsernamePasswordAuthenticationToken(
            "owner", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));

    private static final Authentication STAFF = new UsernamePasswordAuthenticationToken(
            "staff", null, List.of(new SimpleGrantedAuthority("ROLE_USER")));

    @BeforeEach
    void seedStaff() {
        em.createNativeQuery("INSERT INTO rc_user (USER_NAME, PASSWORD, ROLES, ACCOUNT_STATUS) "
                        + "VALUES (:n, 'x', 'ROLE_USER', 'ACTIVE')")
                .setParameter("n", "staff" + System.nanoTime())
                .executeUpdate();
        em.flush();
        staffUserId = ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()")
                .getSingleResult()).intValue();
    }

    private long bsnlRateId() {
        return ((Number) em.createNativeQuery(
                "SELECT RATE_ID FROM acc_commission_rate WHERE OPERATOR_CODE='BSNL' "
                        + "AND ROUTE_CODE='A1TOPUP' AND EFFECTIVE_TO IS NULL")
                .getSingleResult()).longValue();
    }

    private long artlDirectRateId() {
        return ((Number) em.createNativeQuery(
                "SELECT RATE_ID FROM acc_commission_rate WHERE OPERATOR_CODE='ARTL' "
                        + "AND ROUTE_CODE='DIRECT' AND EFFECTIVE_TO IS NULL")
                .getSingleResult()).longValue();
    }

    /** Sells and completes one BSNL recharge, so a SALE movement exists under BSNL's seeded rate. */
    private int sellAndCompleteBsnl(String amount) {
        var settled = settlement.settle(
                List.of(new RequestedRecharge(ServiceType.MOBILE, "9000000002", "BSNL",
                        new BigDecimal(amount), null)),
                List.of(new RequestedTender(SettlementMethod.CASH, new BigDecimal(amount),
                        new BigDecimal(amount), null, null, null)),
                staffUserId, "key-" + System.nanoTime());
        int rechargeId = settled.recharges().get(0).getRechargeId();
        fulfilment.markCompleted(rechargeId, null, null, staffUserId);
        return rechargeId;
    }

    @Test
    @DisplayName("the aggregate arithmetic: 3% recorded, 5% true, on a 100.00 sale is a 2.00 correction")
    void aggregateArithmeticMatchesFloatConsumption() {
        sellAndCompleteBsnl("100.00");
        long bsnl = bsnlRateId();

        rateAdmin.supersede(bsnl, new BigDecimal("5.000000"), LocalDate.now().plusDays(1),
                "confirmed 5%", staffUserId, OWNER);

        var correction = ledgerPostings.postRateCorrection(bsnl, LocalDate.now(),
                "portal confirmed", staffUserId, LocalDateTime.now(), OWNER);

        // 100 * (1 - 0.03) = 97.00 recorded; 100 * (1 - 0.05) = 95.00 true.
        assertEquals(new BigDecimal("2.00"), correction.amount());
        assertEquals("FLOAT_A1TOPUP", correction.debitAccountCode());
        assertEquals("INC_RCHG_COMM", correction.creditAccountCode());
    }

    @Test
    @DisplayName("⚠ the inverse of FloatConsumptionTest.zeroRateAtParity: a zero-rate interval corrects to non-zero")
    void zeroRateIntervalCorrectsOnceTrueRateIsLearned() {
        // BIGTV seeds at RATE_PCT 0.000000 (V25, "provisional zero").
        long bigtv = ((Number) em.createNativeQuery(
                "SELECT RATE_ID FROM acc_commission_rate WHERE OPERATOR_CODE='BIGTV' "
                        + "AND EFFECTIVE_TO IS NULL").getSingleResult()).longValue();

        var settled = settlement.settle(
                List.of(new RequestedRecharge(ServiceType.TV, "02700000001", "BIGTV",
                        new BigDecimal("200.00"), null)),
                List.of(new RequestedTender(SettlementMethod.CASH, new BigDecimal("210.00"),
                        new BigDecimal("210.00"), null, null, null)),
                staffUserId, "key-bigtv-" + System.nanoTime());
        fulfilment.markCompleted(settled.recharges().get(0).getRechargeId(), null, null, staffUserId);

        rateAdmin.supersede(bigtv, new BigDecimal("2.500000"), LocalDate.now().plusDays(1),
                "sold one, portal debited exactly 2.5% less", staffUserId, OWNER);

        var correction = ledgerPostings.postRateCorrection(bigtv, LocalDate.now(),
                "observed", staffUserId, LocalDateTime.now(), OWNER);

        assertEquals(new BigDecimal("5.00"), correction.amount(), "200 * 2.5% = 5.00");
        assertTrue(correction.amount().signum() > 0, "a zero rate must correct to something, not nothing");
    }

    @Test
    @DisplayName("idempotent on replay: a second call with different asOfDate/note returns the same voucher")
    void idempotentOnReplay() {
        sellAndCompleteBsnl("100.00");
        long bsnl = bsnlRateId();
        rateAdmin.supersede(bsnl, new BigDecimal("5.000000"), LocalDate.now().plusDays(1),
                "note", staffUserId, OWNER);

        var first = ledgerPostings.postRateCorrection(bsnl, LocalDate.now(), "first",
                staffUserId, LocalDateTime.now(), OWNER);
        var second = ledgerPostings.postRateCorrection(bsnl, LocalDate.now().plusDays(10),
                "a different note this time", staffUserId, LocalDateTime.now(), OWNER);

        assertEquals(first.voucherId(), second.voucherId());
        assertEquals(first.asOfDate(), second.asOfDate(),
                "the replay must report the ORIGINAL posting's date, not the second call's");
        long count = ((Number) em.createNativeQuery(
                "SELECT COUNT(*) FROM acc_voucher WHERE SOURCE_TYPE='CORRECTION'")
                .getSingleResult()).longValue();
        assertEquals(1, count, "replaying must not post a second voucher");
    }

    @Test
    @DisplayName("⚠ a BONUS_TOPUP rate (ARTL/DIRECT) is refused with a specific reason, not a silent no-op")
    void bonusTopupRateIsRefused() {
        long artl = artlDirectRateId();
        rateAdmin.supersede(artl, new BigDecimal("3.500000"), LocalDate.now().plusDays(1),
                "note", staffUserId, OWNER);

        LedgerPostingException refused = assertThrows(LedgerPostingException.class,
                () -> ledgerPostings.postRateCorrection(artl, LocalDate.now(), "note",
                        staffUserId, LocalDateTime.now(), OWNER));
        assertTrue(refused.getMessage().contains("captured and checked at top-up time"),
                refused.getMessage());
    }

    @Test
    @DisplayName("a rate not yet superseded has nothing to correct against")
    void notYetSupersededIsRefused() {
        long bsnl = bsnlRateId();
        LedgerPostingException refused = assertThrows(LedgerPostingException.class,
                () -> ledgerPostings.postRateCorrection(bsnl, LocalDate.now(), "note",
                        staffUserId, LocalDateTime.now(), OWNER));
        assertTrue(refused.getMessage().contains("has not been superseded"), refused.getMessage());
    }

    @Test
    @DisplayName("a superseded rate with no SALE movement has nothing to correct")
    void noMovementsIsRefused() {
        long bsnl = bsnlRateId();
        rateAdmin.supersede(bsnl, new BigDecimal("5.000000"), LocalDate.now().plusDays(1),
                "note", staffUserId, OWNER);

        LedgerPostingException refused = assertThrows(LedgerPostingException.class,
                () -> ledgerPostings.postRateCorrection(bsnl, LocalDate.now(), "note",
                        staffUserId, LocalDateTime.now(), OWNER));
        assertTrue(refused.getMessage().contains("nothing to correct"), refused.getMessage());
    }

    @Test
    @DisplayName("⚠ staff (ROLE_USER) is refused, checked before any read against the rate table")
    void staffCannotCorrect() {
        // An id that does not even exist: the owner check must still fire first.
        assertThrows(OwnerApprovalRequiredException.class, () -> ledgerPostings.postRateCorrection(
                999_999L, LocalDate.now(), "note", staffUserId, LocalDateTime.now(), STAFF));
    }

    @Test
    @DisplayName("isCorrectable: true for a TXN_RATE wallet (BSNL/A1TOPUP), false for BONUS_TOPUP (ARTL/DIRECT)")
    void isCorrectableMirrorsTheWalletPattern() {
        AccCommissionRate bsnl = rates.findById(bsnlRateId()).orElseThrow();
        AccCommissionRate artl = rates.findById(artlDirectRateId()).orElseThrow();

        assertTrue(ledgerPostings.isCorrectable(bsnl));
        assertFalse(ledgerPostings.isCorrectable(artl));
    }

    @Test
    @DisplayName("isCorrectable does not depend on whether the row is open or closed")
    void isCorrectableIsAWalletPropertyNotARowProperty() {
        long bsnl = bsnlRateId();
        var superseded = rateAdmin.supersede(bsnl, new BigDecimal("5.000000"),
                LocalDate.now().plusDays(1), "note", staffUserId, OWNER);

        assertTrue(ledgerPostings.isCorrectable(superseded.closed()),
                "the now-closed row is on the same BSNL/A1TOPUP wallet, still TXN_RATE");
        assertTrue(ledgerPostings.isCorrectable(superseded.opened()));
    }

    @Test
    @DisplayName("findPostedCorrection is empty before a correction is posted, and reads it back after")
    void findPostedCorrectionReadsBackWhatWasPosted() {
        sellAndCompleteBsnl("100.00");
        long bsnl = bsnlRateId();
        rateAdmin.supersede(bsnl, new BigDecimal("5.000000"), LocalDate.now().plusDays(1),
                "note", staffUserId, OWNER);

        assertTrue(ledgerPostings.findPostedCorrection(bsnl).isEmpty(),
                "nothing posted yet");

        var posted = ledgerPostings.postRateCorrection(bsnl, LocalDate.now(), "portal confirmed",
                staffUserId, LocalDateTime.now(), OWNER);

        var found = ledgerPostings.findPostedCorrection(bsnl).orElseThrow();
        assertEquals(posted.voucherId(), found.voucherId());
        assertEquals(posted.amount(), found.amount());
        assertEquals(posted.asOfDate(), found.asOfDate());
    }
}
