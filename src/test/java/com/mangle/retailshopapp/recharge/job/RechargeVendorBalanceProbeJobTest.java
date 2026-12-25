package com.mangle.retailshopapp.recharge.job;

import com.mangle.retailshopapp.migration.PreCutoverMigrations;

import java.math.BigDecimal;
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

import com.mangle.retailshopapp.config.ClockConfig;
import com.mangle.retailshopapp.recharge.gateway.GatewayResult;
import com.mangle.retailshopapp.recharge.gateway.GatewaySubmitRequest;
import com.mangle.retailshopapp.recharge.gateway.RechargeGateway;

import jakarta.persistence.EntityManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The balance health probe, §5.3/§7 step 6: a {@code BALANCE_PROBE} row per
 * active vendor, logged with no recharge behind it (V45).
 */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ClockConfig.class, RechargeVendorBalanceProbeJob.class,
         RechargeVendorBalanceProbeJobTest.StubGatewayConfig.class})
@DisplayName("RechargeVendorBalanceProbeJob")
class RechargeVendorBalanceProbeJobTest {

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
        registry.add("spring.flyway.target", () -> "45");
        registry.add("spring.flyway.locations", () -> PreCutoverMigrations.location());
        registry.add("spring.flyway.out-of-order", () -> "false");
    }

    /** A stub, not the fake adapter: this test controls the EXACT balance() answer per case. */
    static class StubGatewayConfig {
        static volatile BigDecimal nextBalance = new BigDecimal("12345.00");

        @Bean("A1TOPUP_API")
        RechargeGateway stubGateway() {
            return new RechargeGateway() {
                @Override
                public GatewayResult submit(GatewaySubmitRequest request) {
                    throw new UnsupportedOperationException("not used by this test");
                }

                @Override
                public GatewayResult checkStatus(String vendorOrderId) {
                    throw new UnsupportedOperationException("not used by this test");
                }

                @Override
                public BigDecimal balance() {
                    return nextBalance;
                }
            };
        }
    }

    @Autowired
    private RechargeVendorBalanceProbeJob probeJob;

    @Autowired
    private Map<String, RechargeGateway> gatewaysByVendorCode;

    @Autowired
    private EntityManager em;

    @BeforeEach
    void resetStub() {
        StubGatewayConfig.nextBalance = new BigDecimal("12345.00");
    }

    @Test
    @DisplayName("the stub really is wired under A1TOPUP_API")
    void stubIsWired() {
        assertTrue(gatewaysByVendorCode.containsKey("A1TOPUP_API"));
    }

    @Test
    @DisplayName("a successful balance() logs a BALANCE_PROBE row with no recharge, carrying the figure")
    void successfulProbeLogsTheBalance() {
        probeJob.probe();

        assertEquals("12345.00", scalar("SELECT RAW_RESPONSE FROM rc_vendor_call_log "
                + "WHERE CALL_TYPE = 'BALANCE_PROBE' AND VENDOR_CODE = 'A1TOPUP_API'"));
        assertEquals(0L, count("SELECT COUNT(*) FROM rc_vendor_call_log "
                + "WHERE CALL_TYPE = 'BALANCE_PROBE' AND RECHARGE_ID IS NOT NULL"),
                "a balance probe is never about one recharge");
    }

    @Test
    @DisplayName("a failed balance() (null) logs VENDOR_ERROR/UNKNOWN, never throws")
    void failedProbeLogsVendorError() {
        StubGatewayConfig.nextBalance = null;

        probeJob.probe();

        assertEquals(1L, count("SELECT COUNT(*) FROM rc_vendor_call_log "
                + "WHERE CALL_TYPE = 'BALANCE_PROBE' AND OUTCOME = 'VENDOR_ERROR' "
                + "AND ERROR_CATEGORY = 'UNKNOWN'"));
    }

    @Test
    @DisplayName("probing twice logs two independent rows - this is a recurring health check, not a cache")
    void probingTwiceLogsTwice() {
        probeJob.probe();
        probeJob.probe();

        assertEquals(2L, count("SELECT COUNT(*) FROM rc_vendor_call_log "
                + "WHERE CALL_TYPE = 'BALANCE_PROBE'"));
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
