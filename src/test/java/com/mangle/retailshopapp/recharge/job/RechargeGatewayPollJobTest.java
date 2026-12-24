package com.mangle.retailshopapp.recharge.job;

import com.mangle.retailshopapp.migration.PreCutoverMigrations;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.mangle.retailshopapp.accounting.LedgerPostingService;
import com.mangle.retailshopapp.config.ClockConfig;
import com.mangle.retailshopapp.recharge.domain.RechargeStatus;
import com.mangle.retailshopapp.recharge.domain.ServiceType;
import com.mangle.retailshopapp.recharge.gateway.FakeA1TopupGateway;
import com.mangle.retailshopapp.recharge.gateway.RechargeGateway;
import com.mangle.retailshopapp.recharge.model.RcRecharge;
import com.mangle.retailshopapp.recharge.repo.RcVendorOperatorMapRepository;
import com.mangle.retailshopapp.recharge.repo.RechargeOpenItemsRepository;
import com.mangle.retailshopapp.recharge.service.CreditLedgerService;
import com.mangle.retailshopapp.recharge.service.CustomerDirectoryService;
import com.mangle.retailshopapp.recharge.service.OperatorConfigService;
import com.mangle.retailshopapp.recharge.service.OwnerOnlyGate;
import com.mangle.retailshopapp.recharge.service.RechargeFulfilmentService;
import com.mangle.retailshopapp.recharge.service.RechargeGatewayService;
import com.mangle.retailshopapp.recharge.service.RechargeLedgerPostings;
import com.mangle.retailshopapp.recharge.service.RechargeSettlementService;
import com.mangle.retailshopapp.recharge.service.RechargeSettlementService.RequestedRecharge;
import com.mangle.retailshopapp.recharge.service.RechargeSettlementService.RequestedTender;
import com.mangle.retailshopapp.settings.SettingService;
import com.mangle.retailshopapp.settlement.SettlementMethod;

import jakarta.persistence.EntityManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The background poll's own 60-minute cutoff, and the stuck-{@code PENDING}
 * row joining the failures worklist at that mark (design-vendor-gateway.md
 * §5.1, §5.1.2, §6.2).
 *
 * <p>No {@code @Scheduled} trigger is exercised here — {@link #sweep()} is
 * called directly, the same way other scheduled jobs in this codebase are
 * tested. "Stuck" is simulated with a raw {@code UPDATE} on
 * {@code STATUS_CHANGED_AT}, since there is no fake/movable {@code Clock} in
 * this codebase ({@code ClockConfig} only ever provides the real one) — the
 * same technique other time-sensitive tests already use.
 */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({RechargeSettlementService.class, RechargeFulfilmentService.class,
         RechargeLedgerPostings.class, LedgerPostingService.class,
         OperatorConfigService.class, CustomerDirectoryService.class,
         CreditLedgerService.class, SettingService.class, ClockConfig.class,
         OwnerOnlyGate.class, RechargeGatewayService.class, RechargeGatewayPollJob.class,
         RechargeGatewayPollJobTest.FakeGatewayTestConfig.class})
@DisplayName("RechargeGatewayPollJob and the stuck-PENDING worklist entry")
class RechargeGatewayPollJobTest {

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
        registry.add("spring.flyway.target", () -> "44");
        registry.add("spring.flyway.locations", () -> PreCutoverMigrations.location());
        registry.add("spring.flyway.out-of-order", () -> "false");
    }

    static class FakeGatewayTestConfig {
        @Bean(FakeA1TopupGateway.VENDOR_CODE)
        RechargeGateway a1topupGateway(RcVendorOperatorMapRepository operatorMap) {
            return new FakeA1TopupGateway(operatorMap);
        }
    }

    @Autowired
    private RechargeSettlementService settlement;

    @Autowired
    private RechargeGatewayService gateway;

    @Autowired
    private RechargeGatewayPollJob pollJob;

    @Autowired
    private RechargeOpenItemsRepository openItems;

    @Autowired
    private EntityManager em;

    private int staffUserId;

    @BeforeEach
    void seedStaff() {
        staffUserId = insertStaffUser();
        em.createNativeQuery("INSERT INTO rc_vendor_operator_map "
                        + "(VENDOR_CODE, OPERATOR_CODE, VENDOR_OPERATOR_CODE) "
                        + "VALUES ('A1TOPUP_API', 'BSNL', 'BR')")
                .executeUpdate();
        em.flush();
    }

    @Test
    @DisplayName("a fresh PENDING row, within the cutoff, gets swept and resolved")
    void sweepResolvesAFreshPendingRow() {
        int rechargeId = settleAndSubmit("9000000008"); // digit 8: Pending -> Success

        pollJob.sweep();

        assertEquals(RechargeStatus.COMPLETED, statusOf(rechargeId));
    }

    @Test
    @DisplayName("⚠ a PENDING row past the 60-minute cutoff is excluded from the sweep entirely")
    void sweepExcludesAStuckPendingRow() {
        int rechargeId = settleAndSubmit("9000000008");
        ageStatusChangedAt(rechargeId, 61);

        pollJob.sweep();

        assertEquals(RechargeStatus.PENDING, statusOf(rechargeId),
                "automatic polling must stop at 60 minutes - only a staff check-status call "
                        + "or nothing resolves it from here");
    }

    @Test
    @DisplayName("an empty sweep (nothing PENDING) is a silent no-op")
    void emptySweepDoesNothing() {
        pollJob.sweep();
    }

    @Test
    @DisplayName("⚠ a stuck PENDING row joins the same worklist an unresolved FAILED row shows on")
    void stuckPendingJoinsTheFailuresWorklist() {
        int rechargeId = settleAndSubmit("9000000008");
        ageStatusChangedAt(rechargeId, 61);

        var page = openItems.findUnresolvedFailures(
                java.time.LocalDateTime.now().minusMinutes(60), PageRequest.of(0, 20));

        assertTrue(page.getContent().stream().anyMatch(r -> r.getRechargeId() == rechargeId),
                "the stuck row must surface here even though it never failed");
        assertEquals(RechargeStatus.PENDING,
                page.getContent().stream().filter(r -> r.getRechargeId() == rechargeId)
                        .findFirst().orElseThrow().getStatusCode());
    }

    @Test
    @DisplayName("a fresh PENDING row (within the cutoff) does NOT join the worklist")
    void freshPendingDoesNotJoinTheWorklist() {
        int rechargeId = settleAndSubmit("9000000008");

        var page = openItems.findUnresolvedFailures(
                java.time.LocalDateTime.now().minusMinutes(60), PageRequest.of(0, 20));

        assertTrue(page.getContent().stream().noneMatch(r -> r.getRechargeId() == rechargeId),
                "still within its first hour - this is the foreground/background poll's job, "
                        + "not the worklist's");
    }

    // ------------------------------------------------------------------
    // Fixtures and helpers
    // ------------------------------------------------------------------

    private int settleAndSubmit(String targetNumber) {
        var settled = settlement.settle(
                List.of(new RequestedRecharge(ServiceType.MOBILE, targetNumber, "BSNL",
                        new BigDecimal("199.00"), null)),
                List.of(new RequestedTender(SettlementMethod.CASH, new BigDecimal("199.00"),
                        new BigDecimal("199.00"), null, null, null)),
                staffUserId, "key-poll-" + System.nanoTime());
        int rechargeId = settled.recharges().get(0).getRechargeId();
        gateway.submit(rechargeId);
        return rechargeId;
    }

    private void ageStatusChangedAt(int rechargeId, int minutesAgo) {
        em.createNativeQuery("UPDATE rc_recharge SET STATUS_CHANGED_AT = "
                        + "DATE_SUB(NOW(), INTERVAL :minutes MINUTE) WHERE RECHARGE_ID = :id")
                .setParameter("minutes", minutesAgo)
                .setParameter("id", rechargeId)
                .executeUpdate();
        em.flush();
        em.clear();
    }

    private RechargeStatus statusOf(int rechargeId) {
        em.flush();
        em.clear();
        String status = (String) em.createNativeQuery(
                "SELECT STATUS_CODE FROM rc_recharge WHERE RECHARGE_ID = " + rechargeId)
                .getSingleResult();
        return RechargeStatus.valueOf(status);
    }

    private int insertStaffUser() {
        em.createNativeQuery("INSERT INTO rc_user (USER_NAME, PASSWORD, ROLES, ACCOUNT_STATUS) "
                        + "VALUES (:n, 'x', 'ROLE_USER', 'ACTIVE')")
                .setParameter("n", "staff" + System.nanoTime())
                .executeUpdate();
        em.flush();
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).intValue();
    }
}
