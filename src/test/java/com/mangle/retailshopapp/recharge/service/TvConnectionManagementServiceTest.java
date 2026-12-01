package com.mangle.retailshopapp.recharge.service;

import com.mangle.retailshopapp.migration.PreCutoverMigrations;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.mangle.retailshopapp.apierror.TvConnectionNotFound;
import com.mangle.retailshopapp.apierror.UnknownOperatorException;
import com.mangle.retailshopapp.recharge.model.RcDishtvDtls;
import com.mangle.retailshopapp.recharge.model.request.AddTvConnectionRequest;
import com.mangle.retailshopapp.recharge.model.request.EditTvConnectionRequest;
import com.mangle.retailshopapp.recharge.repo.RcDishtvDtlsRepository;
import com.mangle.retailshopapp.settings.SettingService;

import jakarta.persistence.EntityManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Add, edit, retire — end to end against real MySQL, V36 included
 * (next-session-tv-connections.md §3). "Run it before claiming it works":
 * every assertion reads back from the database through a fresh query rather
 * than trusting the object the service handed back.
 *
 * <p>⚠ {@code spring.flyway.target=36} HERE ONLY. The real application's cap
 * stays at 34 (`application.properties`) — raising it is a deliberate,
 * separate act (`local-dev/OWNER-GATE.md`), not a side effect of this test
 * proving the migration works. Same mechanism {@code OpeningBalanceServiceTest}
 * uses for V35.
 */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({TvConnectionManagementService.class, OperatorConfigService.class,
         SettingService.class, TvConnectionManagementServiceTest.FixedClock.class})
@DisplayName("TV connection add/edit/retire, end to end")
class TvConnectionManagementServiceTest {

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
        registry.add("spring.flyway.locations", () -> PreCutoverMigrations.location());
        registry.add("spring.flyway.out-of-order", () -> "false");
    }

    @TestConfiguration
    static class FixedClock {
        @Bean
        Clock clock() {
            return Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneId.of("UTC"));
        }
    }

    @Autowired private TvConnectionManagementService service;
    @Autowired private RcDishtvDtlsRepository connections;
    @Autowired private EntityManager em;

    @Test
    @DisplayName("add persists a new connection under the given operator")
    void addPersistsConnection() {
        var created = service.add(new AddTvConnectionRequest(
                "V36ADD001", "DISHTV", "9000000001", "Test Person", "9000000002"));
        em.flush();
        em.clear();

        RcDishtvDtls reread = connections.findById("V36ADD001").orElseThrow();
        assertEquals("DISHTV", reread.getDishtvTyp());
        assertEquals("9000000001", reread.getContactNum());
        assertEquals("Test Person", reread.getName());
        assertEquals("9000000002", reread.getWhatsappNum());
        assertTrue(reread.isActive());
        assertNull(reread.getRetiredOn());
        assertEquals("V36ADD001", created.getDishtvNo());
    }

    @Test
    @DisplayName("add with blank optional fields stores them as null, not empty strings")
    void addBlanksBecomeNull() {
        service.add(new AddTvConnectionRequest("V36ADD002", "DISHTV", "  ", "", null));
        em.flush();
        em.clear();

        RcDishtvDtls reread = connections.findById("V36ADD002").orElseThrow();
        assertNull(reread.getContactNum());
        assertNull(reread.getName());
        assertNull(reread.getWhatsappNum());
    }

    @Test
    @DisplayName("find() reports an existing dishtvNo so the controller can return 409 with it")
    void findDetectsDuplicate() {
        service.add(new AddTvConnectionRequest("V36ADD003", "DISHTV", null, null, null));
        em.flush();
        em.clear();

        Optional<RcDishtvDtls> existing = service.find("V36ADD003");
        assertTrue(existing.isPresent());
        assertEquals("DISHTV", existing.get().getDishtvTyp());
    }

    @Test
    @DisplayName("add refuses an operator that is not a TV operator at all")
    void addRefusesNonTvOperator() {
        // RJIO is a real, active MOBILE operator (V25's commission rows name
        // it) — exactly the case §2's validation targets: an operator that
        // resolves but is the wrong kind.
        assertThrows(UnknownOperatorException.class, () -> service.add(
                new AddTvConnectionRequest("V36ADD004", "RJIO", null, null, null)));
    }

    @Test
    @DisplayName("add refuses the TV sentinel code, which exists but is never selectable")
    void addRefusesSentinelOperator() {
        assertThrows(UnknownOperatorException.class, () -> service.add(
                new AddTvConnectionRequest("V36ADD005", "TVOPR_UNKNOWN", null, null, null)));
    }

    @Test
    @DisplayName("edit replaces contactNum/name/whatsappNum and touches nothing else")
    void editReplacesOnlyTheThreeFields() {
        service.add(new AddTvConnectionRequest("V36EDIT01", "DISHTV", "9000000003", "Old Name",
                null));
        em.flush();
        em.clear();

        service.edit("V36EDIT01",
                new EditTvConnectionRequest("9000000004", "New Name", "9000000005"));
        em.flush();
        em.clear();

        RcDishtvDtls reread = connections.findById("V36EDIT01").orElseThrow();
        assertEquals("9000000004", reread.getContactNum());
        assertEquals("New Name", reread.getName());
        assertEquals("9000000005", reread.getWhatsappNum());
        // Untouched: still the operator it was added under.
        assertEquals("DISHTV", reread.getDishtvTyp());
        assertTrue(reread.isActive());
    }

    @Test
    @DisplayName("edit on an unknown dishtvNo is a 404, not a silent no-op")
    void editUnknownConnectionIs404() {
        assertThrows(TvConnectionNotFound.class,
                () -> service.edit("NOSUCHBOX", new EditTvConnectionRequest(null, null, null)));
    }

    @Test
    @DisplayName("retire sets IS_ACTIVE, RETIRED_ON and RETIRED_REASON")
    void retireSetsLifecycleFields() {
        service.add(new AddTvConnectionRequest("V36RETIRE1", "DISHTV", null, null, null));
        em.flush();
        em.clear();

        service.retire("V36RETIRE1", "replaced with a new box");
        em.flush();
        em.clear();

        RcDishtvDtls reread = connections.findById("V36RETIRE1").orElseThrow();
        assertFalse(reread.isActive());
        assertEquals(LocalDate.of(2026, 12, 1), reread.getRetiredOn());
        assertEquals("replaced with a new box", reread.getRetiredReason());
    }

    @Test
    @DisplayName("retire with no reason stores RETIRED_REASON as null, not an empty string")
    void retireWithoutReasonIsNull() {
        service.add(new AddTvConnectionRequest("V36RETIRE2", "DISHTV", null, null, null));
        em.flush();
        em.clear();

        service.retire("V36RETIRE2", null);
        em.flush();
        em.clear();

        RcDishtvDtls reread = connections.findById("V36RETIRE2").orElseThrow();
        assertFalse(reread.isActive());
        assertNull(reread.getRetiredReason());
    }

    @Test
    @DisplayName("retiring an already-retired connection is idempotent: 200, not a transition error")
    void retireIsIdempotent() {
        service.add(new AddTvConnectionRequest("V36RETIRE3", "DISHTV", null, null, null));
        em.flush();
        em.clear();

        service.retire("V36RETIRE3", "first reason");
        em.flush();
        em.clear();

        // A second retire, with a DIFFERENT reason, must not overwrite the
        // first — it is a replay of an already-settled fact, not a new edit.
        RcDishtvDtls replay = service.retire("V36RETIRE3", "second reason, ignored");
        em.flush();
        em.clear();

        assertFalse(replay.isActive());
        RcDishtvDtls reread = connections.findById("V36RETIRE3").orElseThrow();
        assertEquals("first reason", reread.getRetiredReason());
        assertEquals(LocalDate.of(2026, 12, 1), reread.getRetiredOn());
    }

    @Test
    @DisplayName("retire on an unknown dishtvNo is a 404")
    void retireUnknownConnectionIs404() {
        assertThrows(TvConnectionNotFound.class, () -> service.retire("NOSUCHBOX", null));
    }

    @Test
    @DisplayName("a row inserted the way a pre-V36 legacy row was (no lifecycle columns "
            + "named) still lands IS_ACTIVE=1 — the migration's DEFAULT, not this test's doing")
    void preMigrationShapedRowDefaultsToActive() {
        // Mirrors exactly what rc_dishtv_dtls held before V36: only the four
        // original columns. Never through the entity, which would write
        // IS_ACTIVE explicitly either way and prove nothing about the
        // column's own DEFAULT.
        em.createNativeQuery(
                "INSERT INTO rc_dishtv_dtls (DISHTV_NO, DISHTV_TYP, CONTACT_NUM, NAME) "
                        + "VALUES ('V36LEGACY1', 'DISHTV', '9000000006', 'Legacy Row')")
                .executeUpdate();
        em.flush();
        em.clear();

        RcDishtvDtls reread = connections.findById("V36LEGACY1").orElseThrow();
        assertTrue(reread.isActive());
        assertNull(reread.getRetiredOn());
        assertNull(reread.getRetiredReason());
        assertNull(reread.getWhatsappNum());
    }
}
