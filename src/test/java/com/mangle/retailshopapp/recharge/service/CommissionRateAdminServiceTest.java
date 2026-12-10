package com.mangle.retailshopapp.recharge.service;

import com.mangle.retailshopapp.migration.PreCutoverMigrations;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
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
import com.mangle.retailshopapp.apierror.OwnerApprovalRequiredException;
import com.mangle.retailshopapp.apierror.RateNotFoundException;
import com.mangle.retailshopapp.recharge.model.AccCommissionRate;
import com.mangle.retailshopapp.recharge.repo.AccCommissionRateWriteRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The rate-admin screen's one write, against real MySQL
 * (next-session-rates-screen.md, backend scope 5).
 *
 * <p>The container is not optional: {@code uk_rate_key} and {@code ck_rate_pct}
 * are database behaviour, and V25's seeds are what the close-and-supersede
 * write runs against — the same reasoning {@code RechargeLedgerPostingsTest}
 * gives for needing MySQL rather than H2.
 *
 * <p>{@code @DataJpaTest} wraps each test in a transaction rolled back at the
 * end, so the seeded rows a test closes or supersedes are back to their V25
 * shape for the next one — no manual cleanup needed, unlike the purchase
 * tests that insert fixtures of their own.
 */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CommissionRateAdminService.class, LedgerCorrectionRules.class, OwnerOnlyGate.class,
        CommissionRateAdminServiceTest.FixedClock.class})
@DisplayName("CommissionRateAdminService - close and supersede, against MySQL")
class CommissionRateAdminServiceTest {

    @TestConfiguration
    static class FixedClock {
        @Bean
        Clock clock() {
            // Derived from today, not pinned: V25 seeds EFFECTIVE_FROM = CURDATE(),
            // same reasoning as ManualVoucherServiceBonusTopupTest's FixedClock.
            return Clock.fixed(LocalDate.now().atTime(11, 0).atZone(ZoneId.systemDefault())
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
    private CommissionRateAdminService service;

    @Autowired
    private AccCommissionRateWriteRepository rates;

    @Autowired
    private JdbcTemplate jdbc;

    private static final Authentication OWNER = new UsernamePasswordAuthenticationToken(
            "owner", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));

    private static final Authentication STAFF = new UsernamePasswordAuthenticationToken(
            "staff", null, List.of(new SimpleGrantedAuthority("ROLE_USER")));

    private long bigtvRateId() {
        return jdbc.queryForObject(
                "SELECT RATE_ID FROM acc_commission_rate WHERE OPERATOR_CODE='BIGTV' "
                        + "AND ROUTE_CODE='A1TOPUP' AND EFFECTIVE_TO IS NULL",
                Long.class);
    }

    /** Same reasoning as the purchase tests' own NO_STAFF: CRE_BY is genuinely nullable. */
    private static final Integer NO_STAFF = null;

    @Test
    @DisplayName("the owner closes a rate and its successor opens where it left off")
    void supersedeClosesAndOpens() {
        long rateId = bigtvRateId();
        LocalDate closeDate = LocalDate.now().plusDays(1);

        var result = service.supersede(rateId, new BigDecimal("2.750000"), closeDate,
                "observed on the portal", NO_STAFF, OWNER);

        assertEquals(closeDate, result.closed().getEffectiveTo());
        assertEquals(result.opened().getRateId(), result.closed().getSupersededBy());
        assertEquals(closeDate, result.opened().getEffectiveFrom());
        assertNull(result.opened().getEffectiveTo());
        assertEquals(new BigDecimal("2.750000"), result.opened().getRatePct());
        // The successor's identity is the closed row's own, not invented.
        assertEquals(result.closed().getOperatorCode(), result.opened().getOperatorCode());
        assertEquals(result.closed().getRouteCode(), result.opened().getRouteCode());
        assertEquals(result.closed().getPlanTier(), result.opened().getPlanTier());
        assertEquals(result.closed().getMinAmount(), result.opened().getMinAmount());
    }

    @Test
    @DisplayName("⚠ staff (ROLE_USER, not the owner) is refused, and both rows are left untouched")
    void staffCannotSupersede() {
        long rateId = bigtvRateId();
        AccCommissionRate before = rates.findById(rateId).orElseThrow();
        LocalDate beforeEffectiveTo = before.getEffectiveTo();

        assertThrows(OwnerApprovalRequiredException.class, () -> service.supersede(
                rateId, new BigDecimal("2.750000"), LocalDate.now().plusDays(1),
                "note", 2, STAFF));

        AccCommissionRate after = rates.findById(rateId).orElseThrow();
        assertEquals(beforeEffectiveTo, after.getEffectiveTo());
        assertNull(after.getSupersededBy());
        // Nothing was inserted either.
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM acc_commission_rate WHERE OPERATOR_CODE='BIGTV' "
                        + "AND ROUTE_CODE='A1TOPUP'",
                Integer.class);
        assertEquals(1, count);
    }

    @Test
    @DisplayName("no authentication at all is refused the same way")
    void noAuthenticationCannotSupersede() {
        long rateId = bigtvRateId();
        assertThrows(OwnerApprovalRequiredException.class, () -> service.supersede(
                rateId, new BigDecimal("2.750000"), LocalDate.now().plusDays(1),
                "note", null, null));
    }

    @Test
    @DisplayName("a backdated close is refused, and nothing changes")
    void backdatedCloseIsRefused() {
        long rateId = bigtvRateId();
        AccCommissionRate before = rates.findById(rateId).orElseThrow();

        assertThrows(LedgerPostingException.class, () -> service.supersede(
                rateId, new BigDecimal("2.750000"), LocalDate.now().minusDays(1),
                "note", 1, OWNER));

        AccCommissionRate after = rates.findById(rateId).orElseThrow();
        assertEquals(before.getEffectiveTo(), after.getEffectiveTo());
        assertNull(after.getSupersededBy());
    }

    @Test
    @DisplayName("an unknown rate id is a 404, not a 500")
    void unknownRateIsNotFound() {
        assertThrows(RateNotFoundException.class, () -> service.supersede(
                999_999L, new BigDecimal("2.750000"), LocalDate.now().plusDays(1),
                "note", 1, OWNER));
    }

    @Test
    @DisplayName("list() returns every V25 seed row, filterable by operator and route")
    void listFiltersByOperatorAndRoute() {
        List<AccCommissionRate> all = service.list(null, null);
        assertTrue(all.size() >= 12, "V25 seeds twelve rows minimum");

        List<AccCommissionRate> artl = service.list("ARTL", null);
        assertTrue(artl.stream().allMatch(r -> r.getOperatorCode().equals("ARTL")));
        assertEquals(2, artl.size(), "ARTL has DIRECT and A1TOPUP");

        List<AccCommissionRate> artlDirect = service.list("ARTL", "DIRECT");
        assertEquals(1, artlDirect.size());
        assertEquals("DIRECT", artlDirect.get(0).getRouteCode());
    }
}
