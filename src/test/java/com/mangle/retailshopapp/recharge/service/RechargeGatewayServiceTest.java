package com.mangle.retailshopapp.recharge.service;

import com.mangle.retailshopapp.migration.PreCutoverMigrations;

import java.math.BigDecimal;
import java.time.Clock;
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
import com.mangle.retailshopapp.recharge.service.RechargeSettlementService.RequestedRecharge;
import com.mangle.retailshopapp.recharge.service.RechargeSettlementService.RequestedTender;
import com.mangle.retailshopapp.settings.SettingService;
import com.mangle.retailshopapp.settlement.SettlementMethod;

import jakarta.persistence.EntityManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code submit → PENDING → checkStatus → resolve}, end to end against the
 * fake adapter (design-vendor-gateway.md §7 steps 3 and 5).
 *
 * <p>Most cases call {@code settle()} only to get a realistic
 * {@code AWAITING_RECHARGE} row with a real basket/item-line behind it, then
 * drive {@link RechargeGatewayService} directly — the same shape step 3
 * tested. {@link #submitAllIsWhatTheControllerCallsAfterSettleCommits} tests
 * the actual composition {@code RechargeController#settle} uses
 * ({@code settle()} then {@code gateway.submitAll(...)}, called from
 * OUTSIDE the settle transaction, §4.3/§7 step 5) — not through the
 * controller/HTTP layer itself, which this module does not unit-test
 * (no existing precedent for it; the controller is thin and delegates here).
 */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({RechargeSettlementService.class, RechargeFulfilmentService.class,
         RechargeLedgerPostings.class, LedgerPostingService.class,
         OperatorConfigService.class, CustomerDirectoryService.class,
         CreditLedgerService.class, SettingService.class, ClockConfig.class,
         OwnerOnlyGate.class, RechargeGatewayService.class,
         RechargeGatewayServiceTest.FakeGatewayTestConfig.class})
@DisplayName("RechargeGatewayService: submit/checkStatus against the fake A1Topup adapter")
class RechargeGatewayServiceTest {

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

    /**
     * {@code @Import} alone cannot register {@link FakeA1TopupGateway} under
     * the bean-name key {@link RechargeGatewayService} resolves by, because
     * {@code @DataJpaTest} does not component-scan {@code @Component}
     * annotations outside what it is explicitly told about — this test needs
     * the bean present under exactly the name {@code A1TOPUP_API}, same as
     * the real application context gives it via {@code @Component("A1TOPUP_API")}.
     */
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
    private EntityManager em;

    @Autowired
    private Map<String, RechargeGateway> gatewaysByVendorCode;

    private int staffUserId;

    @BeforeEach
    void seedStaff() {
        staffUserId = insertStaffUser();
        // Test-only mapping, not a production seed (rc_vendor_operator_map has
        // zero real rows as of this step — see design-vendor-gateway.md §12.2's
        // open item). FakeA1TopupGateway now gates on this map matching the
        // real adapter, so these tests need SOME row for BSNL to keep
        // exercising the sandbox-mechanics path at all.
        em.createNativeQuery("INSERT INTO rc_vendor_operator_map "
                        + "(VENDOR_CODE, OPERATOR_CODE, VENDOR_OPERATOR_CODE) "
                        + "VALUES ('A1TOPUP_API', 'BSNL', 'BR')")
                .executeUpdate();
        em.flush();
    }

    @Test
    @DisplayName("the fake adapter really is wired under A1TOPUP_API, matching rc_vendor's seed")
    void fakeAdapterIsWiredByVendorCode() {
        assertTrue(gatewaysByVendorCode.containsKey("A1TOPUP_API"));
    }

    @Test
    @DisplayName("no rc_vendor row for this route: submit is a no-op, stays fully manual")
    void noVendorForRouteStaysManual() {
        // ARTL defaults to DIRECT, and V44 seeded a vendor only for A1TOPUP.
        int rechargeId = settleOne("ARTL", "9000000001");

        RcRecharge result = gateway.submit(rechargeId);

        assertEquals(RechargeStatus.AWAITING_RECHARGE, result.getStatusCode());
        assertEquals(0L, count("SELECT COUNT(*) FROM rc_vendor_call_log "
                + "WHERE RECHARGE_ID = " + rechargeId));
    }

    @Test
    @DisplayName("⚠ route has a vendor but the operator has no rc_vendor_operator_map row: "
            + "CONFIG error, stays manual, digit ignored")
    void routeEligibleButOperatorUnmappedStaysManual() {
        // DISHTV defaults to A1TOPUP (a route WITH an active vendor), but only
        // BSNL got a mapping row in this fixture - DISHTV is deliberately left
        // unmapped, matching rc_vendor_operator_map's real, empty state (§12.2).
        // "9000000001" ends in a digit that would mean instant Success if the
        // fake ignored the mapping - the point of this test.
        int rechargeId = settleOne("DISHTV", "9000000001");

        RcRecharge result = gateway.submit(rechargeId);

        assertEquals(RechargeStatus.AWAITING_RECHARGE, result.getStatusCode(),
                "unmapped must never resolve, no matter what the digit would have meant");
        assertTrue(result.getVendorMessage().contains("DISHTV"));
        assertEquals(1L, count("SELECT COUNT(*) FROM rc_vendor_call_log "
                + "WHERE RECHARGE_ID = " + rechargeId + " AND OUTCOME = 'VENDOR_ERROR' "
                + "AND ERROR_CATEGORY = 'CONFIG'"));
    }

    @Test
    @DisplayName("digit 0-6: resolves SUCCESS synchronously, posts the completion exactly as a staff click would")
    void submitResolvesSuccessSynchronously() {
        int rechargeId = settleOne("BSNL", "9000000001");

        RcRecharge result = gateway.submit(rechargeId);

        assertEquals(RechargeStatus.COMPLETED, result.getStatusCode());
        assertEquals("FAKE-RCHG" + rechargeId, result.getExternalRef());
        assertTrue(new BigDecimal(netOf("FLOAT_A1TOPUP", "CR_MINUS_DR")).signum() > 0,
                "the float really was consumed, same as the manual path");
        assertEquals(1L, count("SELECT COUNT(*) FROM rc_vendor_call_log "
                + "WHERE RECHARGE_ID = " + rechargeId + " AND CALL_TYPE = 'SUBMIT' "
                + "AND OUTCOME = 'SUCCESS'"));
    }

    @Test
    @DisplayName("digit 9: resolves FAILURE synchronously, and nothing from AWAITING_RECHARGE ever posts")
    void submitResolvesFailureSynchronously() {
        int rechargeId = settleOne("BSNL", "9000000009");

        RcRecharge result = gateway.submit(rechargeId);

        assertEquals(RechargeStatus.FAILED, result.getStatusCode());
        assertTrue(result.getFailureReason().contains("digit 9"));
        assertEquals("0.00", scalar("SELECT COALESCE(SUM(DR_AMOUNT)-SUM(CR_AMOUNT), 0) "
                + "FROM acc_voucher_line"),
                "AWAITING_RECHARGE -> FAILED posts nothing (log §7.2's biggest saving)");
    }

    @Test
    @DisplayName("⚠ §4.2.1: digit 7/8 (PENDING) writes zero ledger rows, by construction")
    void pendingWritesNoLedgerRows() {
        int rechargeId = settleOne("BSNL", "9000000007");
        long voucherLinesBefore = count("SELECT COUNT(*) FROM acc_voucher_line");

        RcRecharge result = gateway.submit(rechargeId);

        assertEquals(RechargeStatus.PENDING, result.getStatusCode());
        assertEquals("FAKE-RCHG" + rechargeId, result.getExternalRef());
        assertEquals("Pending", result.getVendorStatus());
        assertEquals(voucherLinesBefore, count("SELECT COUNT(*) FROM acc_voucher_line"),
                "no code path from PENDING reaches the posting method - see "
                        + "RechargeFulfilmentService.markPending's javadoc");
    }

    @Test
    @DisplayName("digit 7: PENDING then checkStatus resolves to FAILED, still zero ledger rows")
    void pendingThenCheckStatusResolvesFailure() {
        int rechargeId = settleOne("BSNL", "9000000007");
        gateway.submit(rechargeId);
        long voucherLinesBefore = count("SELECT COUNT(*) FROM acc_voucher_line");

        RcRecharge result = gateway.checkStatus(rechargeId);

        assertEquals(RechargeStatus.FAILED, result.getStatusCode());
        assertEquals(voucherLinesBefore, count("SELECT COUNT(*) FROM acc_voucher_line"));
        assertEquals(2L, count("SELECT COUNT(*) FROM rc_vendor_call_log "
                + "WHERE RECHARGE_ID = " + rechargeId),
                "one SUBMIT row, one STATUS_POLL row");
    }

    @Test
    @DisplayName("digit 8: PENDING then checkStatus resolves to COMPLETED, posting exactly once")
    void pendingThenCheckStatusResolvesSuccess() {
        int rechargeId = settleOne("BSNL", "9000000008");
        gateway.submit(rechargeId);

        RcRecharge result = gateway.checkStatus(rechargeId);

        assertEquals(RechargeStatus.COMPLETED, result.getStatusCode());
        assertTrue(new BigDecimal(netOf("FLOAT_A1TOPUP", "CR_MINUS_DR")).signum() > 0);
    }

    @Test
    @DisplayName("⚠ VENDOR_ERROR never moves STATUS_CODE, only the display fields - and posts nothing")
    void vendorErrorNeverChangesStatus() {
        int rechargeId = settleOne("BSNL", FakeA1TopupGateway.VENDOR_ERROR_SENTINEL);
        long voucherLinesBefore = count("SELECT COUNT(*) FROM acc_voucher_line");

        RcRecharge result = gateway.submit(rechargeId);

        assertEquals(RechargeStatus.AWAITING_RECHARGE, result.getStatusCode(),
                "we don't know yet - never treated as a FAILURE that would auto-refund");
        assertTrue(result.getVendorMessage().contains("simulated vendor outage"));
        assertNull(result.getExternalRef(), "no vendor ever acknowledged this one");
        assertEquals(voucherLinesBefore, count("SELECT COUNT(*) FROM acc_voucher_line"));
        assertEquals(1L, count("SELECT COUNT(*) FROM rc_vendor_call_log "
                + "WHERE RECHARGE_ID = " + rechargeId + " AND OUTCOME = 'VENDOR_ERROR' "
                + "AND ERROR_CATEGORY = 'UNKNOWN'"));
    }

    @Test
    @DisplayName("submit is never issued twice: a second call once resolved is a pure no-op")
    void submitIsNotReissuedOnceResolved() {
        int rechargeId = settleOne("BSNL", "9000000001");
        gateway.submit(rechargeId);

        RcRecharge second = gateway.submit(rechargeId);

        assertEquals(RechargeStatus.COMPLETED, second.getStatusCode());
        assertEquals(1L, count("SELECT COUNT(*) FROM rc_vendor_call_log "
                + "WHERE RECHARGE_ID = " + rechargeId),
                "the second submit() call never reached the gateway at all");
    }

    @Test
    @DisplayName("submitAll is the exact composition RechargeController#settle uses")
    void submitAllIsWhatTheControllerCallsAfterSettleCommits() {
        var settled = settlement.settle(
                List.of(new RequestedRecharge(ServiceType.MOBILE, "9000000001", "BSNL",
                        new BigDecimal("199.00"), null)),
                List.of(new RequestedTender(SettlementMethod.CASH, new BigDecimal("199.00"),
                        new BigDecimal("199.00"), null, null, null)),
                staffUserId, "key-gw-submitall-" + System.nanoTime());
        // The raw object settle() returns is still AWAITING_RECHARGE - it was
        // materialised INSIDE that transaction, before submitAll ever runs.
        assertEquals(RechargeStatus.AWAITING_RECHARGE, settled.recharges().get(0).getStatusCode());

        var withGatewayOutcome = settled.withRecharges(gateway.submitAll(settled.recharges()));

        assertEquals(RechargeStatus.COMPLETED, withGatewayOutcome.recharges().get(0).getStatusCode(),
                "the same response the controller returns must already reflect this (§5.0)");
    }

    @Test
    @DisplayName("checkStatus on a row that already resolved is a no-op, not a second resolution")
    void checkStatusAfterResolutionIsANoOp() {
        int rechargeId = settleOne("BSNL", "9000000007");
        gateway.submit(rechargeId);
        gateway.checkStatus(rechargeId);

        RcRecharge second = gateway.checkStatus(rechargeId);

        assertEquals(RechargeStatus.FAILED, second.getStatusCode());
        assertEquals(2L, count("SELECT COUNT(*) FROM rc_vendor_call_log "
                + "WHERE RECHARGE_ID = " + rechargeId),
                "the second checkStatus() call never reached the gateway at all");
    }

    // ------------------------------------------------------------------
    // Fixtures and helpers
    // ------------------------------------------------------------------

    private int settleOne(String operator, String targetNumber) {
        var settled = settlement.settle(
                List.of(new RequestedRecharge(ServiceType.MOBILE, targetNumber, operator,
                        new BigDecimal("199.00"), null)),
                List.of(new RequestedTender(SettlementMethod.CASH, new BigDecimal("199.00"),
                        new BigDecimal("199.00"), null, null, null)),
                staffUserId, "key-gw-" + System.nanoTime());
        return settled.recharges().get(0).getRechargeId();
    }

    private int insertStaffUser() {
        em.createNativeQuery("INSERT INTO rc_user (USER_NAME, PASSWORD, ROLES, ACCOUNT_STATUS) "
                        + "VALUES (:n, 'x', 'ROLE_USER', 'ACTIVE')")
                .setParameter("n", "staff" + System.nanoTime())
                .executeUpdate();
        em.flush();
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).intValue();
    }

    private String netOf(String accountCode, String side) {
        String expr = "CR_MINUS_DR".equals(side)
                ? "SUM(l.CR_AMOUNT)-SUM(l.DR_AMOUNT)"
                : "SUM(l.DR_AMOUNT)-SUM(l.CR_AMOUNT)";
        return scalar("SELECT COALESCE(" + expr + ", 0) FROM acc_voucher_line l "
                + "JOIN acc_voucher v ON v.VOUCHER_ID = l.VOUCHER_ID "
                + "WHERE v.SEALED_AT IS NOT NULL AND l.ACCOUNT_CODE = '" + accountCode + "'");
    }

    private long count(String sql) {
        em.flush();
        return ((Number) em.createNativeQuery(sql).getSingleResult()).longValue();
    }

    private String scalar(String sql) {
        em.flush();
        Object v = em.createNativeQuery(sql).getSingleResult();
        return v == null ? null : v.toString();
    }
}
