package com.mangle.retailshopapp.recharge.gateway;

import java.math.BigDecimal;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.mangle.retailshopapp.recharge.model.RcVendorOperatorMap;
import com.mangle.retailshopapp.recharge.repo.RcVendorOperatorMapRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The fake adapter's own determinism, against design-vendor-gateway.md §1's
 * sandbox table directly — no Spring context, no database.
 */
@DisplayName("FakeA1TopupGateway matches A1Topup's sandbox table")
class FakeA1TopupGatewayTest {

    private FakeA1TopupGateway gateway;

    @BeforeEach
    void setUp() {
        RcVendorOperatorMapRepository operatorMap = mock(RcVendorOperatorMapRepository.class);
        RcVendorOperatorMap bsnl = new RcVendorOperatorMap();
        bsnl.setVendorCode("A1TOPUP_API");
        bsnl.setOperatorCode("BSNL");
        bsnl.setVendorOperatorCode("BR");
        when(operatorMap.findByVendorCodeAndOperatorCode("A1TOPUP_API", "BSNL"))
                .thenReturn(Optional.of(bsnl));
        when(operatorMap.findByVendorCodeAndOperatorCode("A1TOPUP_API", "UNMAPPED"))
                .thenReturn(Optional.empty());

        gateway = new FakeA1TopupGateway(operatorMap);
    }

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

    @Test
    @DisplayName("⚠ an unmapped operator is CONFIG/VENDOR_ERROR, matching the real adapter's own gate")
    void unmappedOperatorIsConfigErrorLikeTheRealAdapter() {
        GatewaySubmitRequest request = new GatewaySubmitRequest("UNMAPPED", "9000000001",
                new BigDecimal("199.00"), "order-unmapped");

        GatewayResult result = gateway.submit(request);

        assertEquals(GatewayOutcome.VENDOR_ERROR, result.outcome(),
                "a digit in the Success range must not resolve anything for an unmapped operator");
        assertEquals("CONFIG", result.errorCategory());
    }

    private static GatewaySubmitRequest request(String targetNumber) {
        return new GatewaySubmitRequest("BSNL", targetNumber, new BigDecimal("199.00"),
                "order-" + targetNumber);
    }
}
