package com.mangle.retailshopapp.recharge.service;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

import com.mangle.retailshopapp.recharge.gateway.RechargeGateway;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * design-vendor-gateway.md §7 step 7: "§4.3's transaction boundary — verify,
 * don't assume." {@code submit()} must never be reachable from inside a
 * {@code @Transactional} recharge method — §4.3's whole argument for why a
 * slow, failed, or permanently unreachable vendor degrades gracefully rather
 * than threatening the payment depends on this holding, not on anyone
 * remembering to keep it that way.
 *
 * <p>Asserted structurally rather than by timing: {@link RechargeGatewayService}
 * (the only thing that calls a gateway) is a dependency NEITHER
 * {@link RechargeSettlementService} nor {@link RechargeFulfilmentService} can
 * have, which makes calling {@code gateway.submit()}/{@code checkStatus()}
 * from inside either class's {@code @Transactional} methods a compile error,
 * not merely a convention. A future PR could still re-introduce the
 * dependency; THIS is the test that would fail the moment it did, before any
 * integration test even ran.
 *
 * <p>The actual end-to-end sequencing — {@code settle()} commits, THEN
 * {@code gateway.submitAll(...)} runs, called from OUTSIDE it — is exercised
 * for real by {@code RechargeGatewayServiceTest
 * .submitAllIsWhatTheControllerCallsAfterSettleCommits} (§7 step 5); this
 * test is the complementary, timing-independent guard the design doc itself
 * suggested as an alternative to an integration test ("asserting the settle
 * method contains no gateway dependency").
 */
@DisplayName("§4.3: no recharge transaction may depend on the vendor gateway")
class RechargeTransactionBoundaryTest {

    @Test
    @DisplayName("RechargeSettlementService has no field that could reach a RechargeGateway")
    void settlementServiceCannotReachTheGateway() {
        assertNoGatewayDependency(RechargeSettlementService.class);
    }

    @Test
    @DisplayName("RechargeFulfilmentService has no field that could reach a RechargeGateway")
    void fulfilmentServiceCannotReachTheGateway() {
        // markCompleted/markFailed/markPending/recordVendorFault are ALL
        // @Transactional - §4.2.1's invariant already guarantees the ledger
        // posting is unreachable from PENDING/VENDOR_ERROR; this guarantees
        // the gateway call itself is unreachable from ANY of these methods,
        // which is the other half of the same no-I/O-in-a-transaction rule.
        assertNoGatewayDependency(RechargeFulfilmentService.class);
    }

    @Test
    @DisplayName("⚠ settle() really is @Transactional - the method this whole test is guarding")
    void settleIsActuallyTransactional() {
        Method settle = findMethod(RechargeSettlementService.class, "settle");
        assertTrue(settle.isAnnotationPresent(Transactional.class),
                "if settle() ever stopped being @Transactional, this test's whole premise - "
                        + "that I/O inside it is dangerous - would be moot, and that is itself "
                        + "worth knowing, not silently passing");
    }

    @Test
    @DisplayName("⚠ RechargeGatewayService's own public methods are NOT @Transactional")
    void gatewayServiceMethodsAreNotTransactional() {
        // The inverse check: the class that DOES call the gateway must not be
        // wrapped in a transaction either, or the same rule breaks from the
        // other side (see RechargeGatewayService's own class javadoc).
        for (Method m : RechargeGatewayService.class.getDeclaredMethods()) {
            if (!java.lang.reflect.Modifier.isPublic(m.getModifiers())) {
                continue;
            }
            assertFalse(m.isAnnotationPresent(Transactional.class),
                    "RechargeGatewayService." + m.getName() + "() must stay non-transactional - "
                            + "it is the one place that calls an external gateway");
        }
    }

    private static void assertNoGatewayDependency(Class<?> serviceClass) {
        for (Field field : serviceClass.getDeclaredFields()) {
            Class<?> type = field.getType();
            boolean direct = RechargeGateway.class.isAssignableFrom(type)
                    || RechargeGatewayService.class.isAssignableFrom(type);
            boolean viaGeneric = mentionsRechargeGateway(field.getGenericType());
            if (direct || viaGeneric) {
                fail(serviceClass.getSimpleName() + "." + field.getName() + " (" + type.getName()
                        + ") could reach a RechargeGateway - §4.3 forbids any I/O-capable "
                        + "dependency on a class with a @Transactional method");
            }
        }
    }

    /** Catches {@code Map<String, RechargeGateway>} specifically, not every {@code Map} field. */
    private static boolean mentionsRechargeGateway(Type type) {
        if (!(type instanceof ParameterizedType parameterized)) {
            return false;
        }
        for (Type arg : parameterized.getActualTypeArguments()) {
            if (arg instanceof Class<?> argClass && RechargeGateway.class.isAssignableFrom(argClass)) {
                return true;
            }
        }
        return false;
    }

    private static Method findMethod(Class<?> owner, String name) {
        List<Method> matches = Arrays.stream(owner.getDeclaredMethods())
                .filter(m -> m.getName().equals(name))
                .toList();
        if (matches.isEmpty()) {
            fail("no method named " + name + " on " + owner.getSimpleName());
        }
        return matches.get(0);
    }
}
