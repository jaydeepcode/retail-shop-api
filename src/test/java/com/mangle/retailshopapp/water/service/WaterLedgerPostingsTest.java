package com.mangle.retailshopapp.water.service;

import com.mangle.retailshopapp.migration.PreCutoverMigrations;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.mangle.retailshopapp.accounting.LedgerPostingService;
import com.mangle.retailshopapp.accounting.PostedVoucher;
import com.mangle.retailshopapp.accounting.repo.AccVoucherLineRepository;
import com.mangle.retailshopapp.customer.model.CustomerTripLedger;
import com.mangle.retailshopapp.customer.repo.CustomerTripLedgerRepository;
import com.mangle.retailshopapp.sales.model.RcTxnHeader;
import com.mangle.retailshopapp.water.model.CustomerPayment;
import com.mangle.retailshopapp.water.model.PaymentMethod;
import com.mangle.retailshopapp.water.model.PumpUsed;
import com.mangle.retailshopapp.water.model.TripStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * E13, E15 and E14 against real MySQL, with V23's triggers live — same reason
 * {@code TicketLedgerPostingsTest} needs a container: the leg arithmetic's
 * whole point is a database behaviour H2 does not have.
 *
 * <p>No new migration: every account these postings touch (V21) and
 * {@code wt_purchase_details} itself (pre-cutover) exist well below this
 * slice's own work, so the target is simply this repo's current head.
 */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({WaterLedgerPostings.class, LedgerPostingService.class})
@DisplayName("Water's two ledger postings, against MySQL")
class WaterLedgerPostingsTest {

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
        registry.add("spring.flyway.target", () -> "36");
        registry.add("spring.flyway.locations", PreCutoverMigrations::location);
        registry.add("spring.flyway.out-of-order", () -> "false");
    }

    private static final LocalDateTime WHEN = LocalDate.now().atTime(11, 30, 0);

    /**
     * {@code wt_purchase_details} is a pre-Flyway table
     * (local-dev/01-pre-flyway-remainder.sql) that {@code db/legacy-baseline.sql}
     * deliberately omits (its own scope note: only "the eight tables V9-V12
     * reference"), so no Flyway migration creates it either — {@code
     * OpeningBalanceServiceTest} hits the same gap, but only ever inserts into
     * it by hand-written SQL, so its own minimal 7-column version is enough for
     * it. {@code CustomerTripLedger} is a full JPA entity, and {@link
     * CustomerTripLedgerRepository#saveAndFlush} writes every mapped column —
     * {@code PUMP_USED_CODE}, {@code STATUS_CODE} and the auto-stop columns
     * included — so this needs the table local-dev/start.sh actually mounts,
     * copied column for column from there.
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
                    + "CRE_BY VARCHAR(255) NOT NULL, PUMP_USED_CODE VARCHAR(30) NULL, "
                    + "STATUS_CODE VARCHAR(30) NULL, start_time DATETIME NULL, "
                    + "end_time DATETIME NULL, expected_duration_sec INT NULL, "
                    + "auto_stop_scheduled TINYINT(1) NULL DEFAULT 0, "
                    + "auto_stopped TINYINT(1) NULL DEFAULT 0, "
                    + "auto_stop_attempted_at DATETIME NULL, PRIMARY KEY (ID))");
        }
    }

    @Autowired
    private WaterLedgerPostings postings;

    @Autowired
    private CustomerTripLedgerRepository trips;

    @Autowired
    private AccVoucherLineRepository voucherLines;

    @Autowired
    private JdbcTemplate jdbc;

    // ---------------------------------------------------------------- fixtures

    /** {@code REQUIRES_PARTY = TRUE} on AR_WATER/ADV_WATER needs a real row to point at. */
    private Integer aCustomer() {
        jdbc.update("INSERT INTO rs_cust_dtls (FIRST_NAME, LAST_NAME, CONTACT_NUM) "
                + "VALUES ('Ramesh', 'Pawar', '9960448201')");
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Integer.class);
    }

    private CustomerTripLedger completedTrip(Integer customerId, String amount) {
        CustomerTripLedger trip = new CustomerTripLedger();
        trip.setCustId(customerId);
        trip.setTripDateTime(WHEN);
        trip.setCreditAmount(new BigDecimal(amount));
        trip.setDepositAmount(BigDecimal.ZERO);
        trip.setBalanceAmount(new BigDecimal(amount));
        trip.setCredBy("staff");
        trip.setPumpUsed(PumpUsed.INSIDE);
        trip.setStatus(TripStatus.COMPLETED);
        trip.setStartTime(WHEN.minusMinutes(5));
        trip.setEndTime(WHEN);
        return trips.saveAndFlush(trip);
    }

    private static RcTxnHeader receiptHeader(int txnId) {
        RcTxnHeader header = new RcTxnHeader();
        header.setTxnId(txnId);
        header.setTxnDttm(WHEN);
        return header;
    }

    private static CustomerPayment payment(String amount, PaymentMethod method) {
        CustomerPayment payment = new CustomerPayment();
        payment.setPaymentAmount(new BigDecimal(amount));
        payment.setPaymentMode(method);
        return payment;
    }

    private List<String> legs(long voucherId) {
        return jdbc.queryForList(
                "SELECT CONCAT_WS('|', ACCOUNT_CODE, DR_AMOUNT, CR_AMOUNT, COALESCE(PARTY_CUST_ID, '-')) "
                        + "FROM acc_voucher_line WHERE VOUCHER_ID = ? ORDER BY ACCOUNT_CODE",
                String.class, voucherId);
    }

    // ---------------------------------------------------------------- E13/E15

    @Nested
    @DisplayName("E13 — trip completes, no advance on file")
    class E13 {

        @Test
        @DisplayName("a clean customer's first trip debits AR_WATER")
        @Transactional(propagation = Propagation.REQUIRED)
        void firstTripIsDebt() {
            Integer customerId = aCustomer();
            CustomerTripLedger trip = completedTrip(customerId, "40.00");

            PostedVoucher posted = postings.postTripCompletion(trip, null);

            assertEquals(List.of(
                            "AR_WATER|40.00|0.00|" + customerId,
                            "INC_WATER_TRIP|0.00|40.00|-"),
                    legs(posted.voucherId()));
        }

        @Test
        @DisplayName("a customer with existing debt still debits AR_WATER, not a split")
        @Transactional(propagation = Propagation.REQUIRED)
        void existingDebtStaysOnArWater() {
            Integer customerId = aCustomer();
            postings.postTripCompletion(completedTrip(customerId, "40.00"), null);

            CustomerTripLedger second = completedTrip(customerId, "20.00");
            PostedVoucher posted = postings.postTripCompletion(second, null);

            assertEquals(List.of(
                            "AR_WATER|20.00|0.00|" + customerId,
                            "INC_WATER_TRIP|0.00|20.00|-"),
                    legs(posted.voucherId()));
        }
    }

    @Nested
    @DisplayName("E15 — trip completes against an advance")
    class E15 {

        @Test
        @DisplayName("an advance on file is debited instead of AR_WATER, with no cash leg")
        @Transactional(propagation = Propagation.REQUIRED)
        void advanceIsConsumed() {
            Integer customerId = aCustomer();
            // Nothing owed, so the whole payment becomes an advance (E14).
            postings.postPayment(customerId, payment("80.00", PaymentMethod.CASH),
                    receiptHeader(501), null);

            CustomerTripLedger trip = completedTrip(customerId, "40.00");
            PostedVoucher posted = postings.postTripCompletion(trip, null);

            assertEquals(List.of(
                            "ADV_WATER|40.00|0.00|" + customerId,
                            "INC_WATER_TRIP|0.00|40.00|-"),
                    legs(posted.voucherId()));
        }

        @Test
        @DisplayName("exactly exhausting the advance leaves the combined position at zero")
        @Transactional(propagation = Propagation.REQUIRED)
        void exactlyExhausted() {
            Integer customerId = aCustomer();
            postings.postPayment(customerId, payment("40.00", PaymentMethod.CASH),
                    receiptHeader(502), null);
            postings.postTripCompletion(completedTrip(customerId, "40.00"), null);

            assertEquals(BigDecimal.ZERO.setScale(2),
                    voucherLines.netPosition(customerId, List.of("AR_WATER", "ADV_WATER")));
        }
    }

    // ---------------------------------------------------------------- E14

    @Nested
    @DisplayName("E14 — the split-receipt rule")
    class E14 {

        @Test
        @DisplayName("design-ledger.md §11.4's own worked example: ₹200 against ₹120 owed")
        @Transactional(propagation = Propagation.REQUIRED)
        void specExample() {
            Integer customerId = aCustomer();
            postings.postTripCompletion(completedTrip(customerId, "120.00"), null);

            PostedVoucher posted = postings.postPayment(customerId,
                    payment("200.00", PaymentMethod.CASH), receiptHeader(503), null);

            assertEquals(List.of(
                            "ADV_WATER|0.00|80.00|" + customerId,
                            "AR_WATER|0.00|120.00|" + customerId,
                            "CASH_WATER|200.00|0.00|-"),
                    legs(posted.voucherId()));
        }

        @Test
        @DisplayName("paying less than owed settles AR_WATER only, no advance leg")
        @Transactional(propagation = Propagation.REQUIRED)
        void partialPaymentHasNoAdvanceLeg() {
            Integer customerId = aCustomer();
            postings.postTripCompletion(completedTrip(customerId, "100.00"), null);

            PostedVoucher posted = postings.postPayment(customerId,
                    payment("60.00", PaymentMethod.UPI), receiptHeader(504), null);

            assertEquals(List.of(
                            "AR_WATER|0.00|60.00|" + customerId,
                            "UPI_CLEARING|60.00|0.00|-"),
                    legs(posted.voucherId()));
        }

        @Test
        @DisplayName("nothing owed: the whole payment is an advance, no AR_WATER leg")
        @Transactional(propagation = Propagation.REQUIRED)
        void nothingOwedIsPureAdvance() {
            Integer customerId = aCustomer();

            PostedVoucher posted = postings.postPayment(customerId,
                    payment("50.00", PaymentMethod.CASH), receiptHeader(505), null);

            assertEquals(List.of(
                            "ADV_WATER|0.00|50.00|" + customerId,
                            "CASH_WATER|50.00|0.00|-"),
                    legs(posted.voucherId()));
        }

        @Test
        @DisplayName("UPI lands in UPI_CLEARING, cash in CASH_WATER")
        @Transactional(propagation = Propagation.REQUIRED)
        void methodPicksTheAccount() {
            Integer customerId = aCustomer();
            PostedVoucher posted = postings.postPayment(customerId,
                    payment("30.00", PaymentMethod.UPI), receiptHeader(506), null);

            assertEquals(List.of(
                            "ADV_WATER|0.00|30.00|" + customerId,
                            "UPI_CLEARING|30.00|0.00|-"),
                    legs(posted.voucherId()));
        }
    }

    // ---------------------------------------------------------------- idempotency

    @Nested
    @DisplayName("idempotency")
    class Idempotency {

        @Test
        @DisplayName("the trip key is WATER_TRIP:wt_purchase_details#<id>:COMPLETED")
        @Transactional(propagation = Propagation.REQUIRED)
        void tripKeyFormat() {
            Integer customerId = aCustomer();
            CustomerTripLedger trip = completedTrip(customerId, "40.00");
            PostedVoucher posted = postings.postTripCompletion(trip, null);

            assertEquals("WATER_TRIP:wt_purchase_details#" + trip.getId() + ":COMPLETED",
                    jdbc.queryForObject(
                            "SELECT IDEMPOTENCY_KEY FROM acc_voucher WHERE VOUCHER_ID = ?",
                            String.class, posted.voucherId()));
        }

        @Test
        @DisplayName("the receipt key is WATER_RECEIPT:rc_txn_header#<id>:SETTLED")
        @Transactional(propagation = Propagation.REQUIRED)
        void receiptKeyFormat() {
            Integer customerId = aCustomer();
            PostedVoucher posted = postings.postPayment(customerId,
                    payment("40.00", PaymentMethod.CASH), receiptHeader(507), null);

            assertEquals("WATER_RECEIPT:rc_txn_header#507:SETTLED",
                    jdbc.queryForObject(
                            "SELECT IDEMPOTENCY_KEY FROM acc_voucher WHERE VOUCHER_ID = ?",
                            String.class, posted.voucherId()));
        }

        @Test
        @DisplayName("a replayed trip key writes nothing a second time")
        @Transactional(propagation = Propagation.REQUIRED)
        void tripReplay() {
            Integer customerId = aCustomer();
            CustomerTripLedger trip = completedTrip(customerId, "40.00");

            PostedVoucher first = postings.postTripCompletion(trip, null);
            PostedVoucher second = postings.postTripCompletion(trip, null);

            assertEquals(first.voucherId(), second.voucherId());
            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM acc_voucher WHERE SOURCE_TYPE = 'WATER_TRIP'",
                    Integer.class));
        }
    }

    @Test
    @DisplayName("⚠ MANDATORY — posting outside a transaction is refused")
    // NOT_SUPPORTED suspends @DataJpaTest's own transaction, the same reason
    // TicketLedgerPostingsTest needs it: without it the test method itself is a
    // transaction, so MANDATORY is trivially satisfied and proves nothing.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void mandatoryPropagation() {
        CustomerTripLedger trip = new CustomerTripLedger();
        trip.setId(999_999);
        trip.setCustId(1);
        trip.setCreditAmount(new BigDecimal("40.00"));
        trip.setEndTime(WHEN);

        assertThrows(org.springframework.transaction.IllegalTransactionStateException.class, () ->
                postings.postTripCompletion(trip, null));
    }
}
