package com.mangle.retailshopapp.recharge.gateway;

import java.math.BigDecimal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The fake adapter's own determinism, against design-vendor-gateway.md §1's
 * sandbox table directly — no Spring context, no database.
 */
@DisplayName("FakeA1TopupGateway matches A1Topup's sandbox table")
class FakeA1TopupGatewayTest {

    private final FakeA1TopupGateway gateway = new FakeA1TopupGateway();

    @Test
    @DisplayName("last digit 0-6 resolves Success synchronously")
    void zeroToSixIsSynchronousSuccess() {
        for (int digit = 0; digit <= 6; digit++) {
            GatewayResult result = gateway.submit(request("900000000" + digit));
            assertEquals(GatewayOutcome.SUCCESS, result.outcome(), "digit " + digit);
            assertEquals("FAKE-order-900000000" + digit, result.vendorTxId());
        }
    }

    @Test
    @DisplayName("last digit 9 resolves Failure synchronously")
    void nineIsSynchronousFailure() {
        GatewayResult result = gateway.submit(request("9000000009"));
        assertEquals(GatewayOutcome.FAILURE, result.outcome());
        assertTrue(result.vendorMessage().contains("digit 9"));
    }

    @Test
    @DisplayName("last digit 7 is Pending, then resolves Failure on checkStatus")
    void sevenIsPendingThenFailure() {
        GatewayResult submitted = gateway.submit(request("9000000007"));
        assertEquals(GatewayOutcome.PENDING, submitted.outcome());

        GatewayResult polled = gateway.checkStatus("order-9000000007");
        assertEquals(GatewayOutcome.FAILURE, polled.outcome());
    }

    @Test
    @DisplayName("last digit 8 is Pending, then resolves Success on checkStatus")
    void eightIsPendingThenSuccess() {
        GatewayResult submitted = gateway.submit(request("9000000008"));
        assertEquals(GatewayOutcome.PENDING, submitted.outcome());

        GatewayResult polled = gateway.checkStatus("order-9000000008");
        assertEquals(GatewayOutcome.SUCCESS, polled.outcome());
    }

    @Test
    @DisplayName("checkStatus on an order that resolved synchronously just re-confirms it")
    void checkStatusOnAnAlreadySyncResolvedOrderReconfirms() {
        gateway.submit(request("9000000001"));
        GatewayResult polled = gateway.checkStatus("order-9000000001");
        assertEquals(GatewayOutcome.SUCCESS, polled.outcome());
    }

    @Test
    @DisplayName("the VENDOR_ERROR sentinel is a fake-only hook, not part of the real table")
    void vendorErrorSentinel() {
        GatewayResult result = gateway.submit(request(FakeA1TopupGateway.VENDOR_ERROR_SENTINEL));
        assertEquals(GatewayOutcome.VENDOR_ERROR, result.outcome());
        assertNull(result.vendorTxId(), "no vendor ever acknowledged this one");
        assertEquals("UNKNOWN", result.errorCategory());
    }

    @Test
    @DisplayName("balance is a fixed, positive, best-effort figure")
    void balanceIsPositive() {
        assertTrue(gateway.balance().compareTo(BigDecimal.ZERO) > 0);
    }

    private static GatewaySubmitRequest request(String targetNumber) {
        return new GatewaySubmitRequest("BSNL", targetNumber, new BigDecimal("199.00"),
                "order-" + targetNumber);
    }
}
