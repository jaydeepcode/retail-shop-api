package com.mangle.retailshopapp.recharge.service;

import com.mangle.retailshopapp.migration.PreCutoverMigrations;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.mangle.retailshopapp.accounting.LedgerPostingException;
import com.mangle.retailshopapp.accounting.LedgerPostingService;
import com.mangle.retailshopapp.apierror.CustomerNotFound;
import com.mangle.retailshopapp.config.ClockConfig;
import com.mangle.retailshopapp.recharge.model.request.CreditSettlementRequest;
import com.mangle.retailshopapp.recharge.model.response.CreditSettlementResponse;
import com.mangle.retailshopapp.settings.SettingService;
import com.mangle.retailshopapp.settlement.SettlementMethod;

import jakarta.persistence.EntityManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #16 against real MySQL, with V23's balance trigger live
 * (next-session-s6.md step 10, design-ledger.md §6.3).
 *
 * <p>The container is not optional, for the same reason
 * {@code RechargeLedgerPostingsTest}'s class comment gives: the whole point of
 * this service is leg arithmetic that only a real voucher-sealing trigger can
 * confirm balances, plus a window-function native query MySQL actually runs.
 */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CreditSettlementService.class, LedgerPostingService.class, CustomerDirectoryService.class,
         SettingService.class, ClockConfig.class})
@DisplayName("#16 — the credit tab settlement, against MySQL")
class CreditSettlementServiceTest {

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
    private CreditSettlementService service;

    @Autowired
    private EntityManager em;

    private int staffUserId;
    private int customerId;

    @BeforeEach
    void seed() {
        staffUserId = insertStaffUser();
        customerId = insertCustomer("Asha", "Patil", "9000000" + System.nanoTime() % 1000);
    }

    // ------------------------------------------------------------------
    // The worked example design-ledger.md §6.3 / implementation-plan.md §0.7 give
    // ------------------------------------------------------------------

    @Test
    @DisplayName("owes AR_WATER (older) + AR_RECHARGE, a partial payment clears only the older one")
    void oldestAccountFirst() {
        postArLeg("AR_WATER", "2000.00", LocalDateTime.now().minusDays(10));
        postArLeg("AR_RECHARGE", "49.00", LocalDateTime.now().minusDays(2));

        CreditSettlementResponse response = service.settle(customerId,
                new CreditSettlementRequest(new BigDecimal("100.00"), SettlementMethod.CASH, null, null),
                "idem-" + System.nanoTime(), staffUserId);

        assertFalse(response.replayed());
        assertEquals(new BigDecimal("100.00"), response.amountReceived());
        assertEquals(1, response.allocations().size(),
                "the whole payment goes to the older account; AR_RECHARGE is untouched");
        assertEquals("AR_WATER", response.allocations().get(0).accountCode());
        assertEquals(new BigDecimal("100.00"), response.allocations().get(0).amount());

        assertEquals(new BigDecimal("1900.00"), balanceOf("AR_WATER"));
        assertEquals(new BigDecimal("49.00"), balanceOf("AR_RECHARGE"), "untouched");

        // One DPAM mirror row, for the one AR_* leg actually credited.
        assertEquals(1, dpamRowCount());
        assertEquals(new BigDecimal("100.00"), dpamTotal());
    }

    @Test
    @DisplayName("a payment that clears everything and more holds the rest as an advance")
    void surplusBecomesAdvance() {
        postArLeg("AR_RECHARGE", "49.00", LocalDateTime.now().minusDays(2));

        CreditSettlementResponse response = service.settle(customerId,
                new CreditSettlementRequest(new BigDecimal("149.00"), SettlementMethod.CASH, null, null),
                "idem-" + System.nanoTime(), staffUserId);

        assertEquals(2, response.allocations().size());
        assertEquals("AR_RECHARGE", response.allocations().get(0).accountCode());
        assertEquals(new BigDecimal("49.00"), response.allocations().get(0).amount());
        assertEquals("ADV_RECHARGE", response.allocations().get(1).accountCode());
        assertEquals(new BigDecimal("100.00"), response.allocations().get(1).amount());

        assertEquals(new BigDecimal("0.00"), balanceOf("AR_RECHARGE"));

        // §6.3: the ADV_RECHARGE surplus leg is NOT an AR_* leg, so it is never
        // mirrored. Only the 49.00 that actually paid down AR_RECHARGE is.
        assertEquals(1, dpamRowCount());
        assertEquals(new BigDecimal("49.00"), dpamTotal());
    }

    @Test
    @DisplayName("owing nothing, the whole payment becomes an advance")
    void nothingOwedWholePaymentIsAdvance() {
        CreditSettlementResponse response = service.settle(customerId,
                new CreditSettlementRequest(new BigDecimal("80.00"), SettlementMethod.CASH, null, "top up"),
                "idem-" + System.nanoTime(), staffUserId);

        assertEquals(1, response.allocations().size());
        assertEquals("ADV_RECHARGE", response.allocations().get(0).accountCode());
        assertEquals(0, dpamRowCount(), "no AR_* leg was touched, so nothing is mirrored");
    }

    // ------------------------------------------------------------------
    // Idempotency
    // ------------------------------------------------------------------

    @Test
    @DisplayName("the same Idempotency-Key twice writes nothing the second time")
    void replayWritesNothingTwice() {
        postArLeg("AR_RECHARGE", "49.00", LocalDateTime.now().minusDays(2));
        String key = "idem-" + System.nanoTime();
        CreditSettlementRequest request =
                new CreditSettlementRequest(new BigDecimal("49.00"), SettlementMethod.CASH, null, null);

        CreditSettlementResponse first = service.settle(customerId, request, key, staffUserId);
        CreditSettlementResponse second = service.settle(customerId, request, key, staffUserId);

        assertFalse(first.replayed());
        assertTrue(second.replayed());
        assertEquals(first.voucher().voucherId(), second.voucher().voucherId());
        assertEquals(new BigDecimal("0.00"), balanceOf("AR_RECHARGE"),
                "settled exactly once, not twice");
        assertEquals(1, dpamRowCount(), "the mirror is written once, on the real post only");

        // service.replayed() is NOT exercised here: it is REQUIRES_NEW, for the
        // controller's duplicate-key race recovery on a connection separate from
        // the one that is still holding this test's own open, uncommitted
        // @DataJpaTest transaction — which is exactly why it cannot see this
        // test's writes before they commit. The ordinary retry path above
        // (settle() called twice) is what every real second click takes;
        // replayed() is proven by the identical pattern in
        // UpiSettlementServiceTest and OpeningBalanceServiceTest.
    }

    // ------------------------------------------------------------------
    // Refusals
    // ------------------------------------------------------------------

    @Test
    @DisplayName("a settlement cannot be tendered on credit")
    void creditMethodRefused() {
        assertThrows(LedgerPostingException.class, () -> service.settle(customerId,
                new CreditSettlementRequest(new BigDecimal("10.00"), SettlementMethod.CREDIT, null, null),
                "idem-" + System.nanoTime(), staffUserId));
    }

    @Test
    @DisplayName("a UPI settlement with no reference is refused")
    void upiWithoutReferenceRefused() {
        assertThrows(LedgerPostingException.class, () -> service.settle(customerId,
                new CreditSettlementRequest(new BigDecimal("10.00"), SettlementMethod.UPI, null, null),
                "idem-" + System.nanoTime(), staffUserId));
    }

    @Test
    @DisplayName("an unknown customer is a 404, not a posting")
    void unknownCustomerRefused() {
        assertThrows(CustomerNotFound.class, () -> service.settle(999999,
                new CreditSettlementRequest(new BigDecimal("10.00"), SettlementMethod.CASH, null, null),
                "idem-" + System.nanoTime(), staffUserId));
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    /**
     * Posts a two-leg voucher that puts a debit on {@code accountCode} against
     * {@code customerId} — standing in for whatever sale or opening entry put
     * the debt there, without needing this test to depend on that machinery.
     */
    private void postArLeg(String accountCode, String amount, LocalDateTime when) {
        // Three steps, unsealed until the legs are in — the same order
        // LedgerPostingService.post uses, and the only order V23's trigger 1
        // accepts: it refuses a leg on an already-sealed header.
        em.createNativeQuery("INSERT INTO acc_voucher "
                        + "(VOUCHER_TYPE, VOUCHER_DATE, VOUCHER_DTTM, NARRATION, SOURCE_TYPE, "
                        + " SOURCE_REF, CRE_BY) "
                        + "VALUES ('SALES', :d, :dt, 'test fixture', 'RECHARGE_SALE', "
                        + " CONCAT('test#', :dt), :staff)")
                .setParameter("d", when.toLocalDate())
                .setParameter("dt", when)
                .setParameter("staff", staffUserId)
                .executeUpdate();
        long voucherId = ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult())
                .longValue();

        em.createNativeQuery("INSERT INTO acc_voucher_line "
                        + "(VOUCHER_ID, LINE_NO, ACCOUNT_CODE, DR_AMOUNT, CR_AMOUNT, PARTY_CUST_ID) "
                        + "VALUES (:v, 1, :acct, :amt, 0.00, :cust)")
                .setParameter("v", voucherId).setParameter("acct", accountCode)
                .setParameter("amt", new BigDecimal(amount)).setParameter("cust", customerId)
                .executeUpdate();
        em.createNativeQuery("INSERT INTO acc_voucher_line "
                        + "(VOUCHER_ID, LINE_NO, ACCOUNT_CODE, DR_AMOUNT, CR_AMOUNT) "
                        + "VALUES (:v, 2, 'RCHG_PENDING', 0.00, :amt)")
                .setParameter("v", voucherId).setParameter("amt", new BigDecimal(amount))
                .executeUpdate();
        em.createNativeQuery("UPDATE acc_voucher SET SEALED_AT = :dt WHERE VOUCHER_ID = :v")
                .setParameter("dt", when).setParameter("v", voucherId)
                .executeUpdate();
        em.flush();
    }

    private BigDecimal balanceOf(String accountCode) {
        Object sum = em.createQuery("select coalesce(sum(l.drAmount - l.crAmount), 0) "
                        + "from AccVoucherLine l "
                        + "where l.accountCode = :a and l.partyCustId = :c")
                .setParameter("a", accountCode).setParameter("c", customerId)
                .getSingleResult();
        return ((BigDecimal) sum).setScale(2);
    }

    private long dpamRowCount() {
        return ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM rc_credit_req WHERE CUST_ID = :c AND REQ_TYPE = 'DPAM'")
                .setParameter("c", customerId)
                .getSingleResult()).longValue();
    }

    private BigDecimal dpamTotal() {
        Object sum = em.createNativeQuery(
                        "SELECT COALESCE(SUM(REQ_AMT), 0) FROM rc_credit_req "
                                + "WHERE CUST_ID = :c AND REQ_TYPE = 'DPAM'")
                .setParameter("c", customerId)
                .getSingleResult();
        return ((BigDecimal) sum).setScale(2);
    }

    private int insertStaffUser() {
        em.createNativeQuery("INSERT INTO rc_user (USER_NAME, PASSWORD, ROLES, ACCOUNT_STATUS) "
                        + "VALUES (:n, 'x', 'ROLE_USER', 'ACTIVE')")
                .setParameter("n", "staff" + System.nanoTime())
                .executeUpdate();
        em.flush();
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult())
                .intValue();
    }

    private int insertCustomer(String first, String last, String contact) {
        em.createNativeQuery("INSERT INTO rs_cust_dtls (FIRST_NAME, LAST_NAME, CONTACT_NUM) "
                        + "VALUES (:f, :l, :c)")
                .setParameter("f", first).setParameter("l", last).setParameter("c", contact)
                .executeUpdate();
        em.flush();
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult())
                .intValue();
    }
}
