package com.mangle.retailshopapp.recharge.gateway;

import java.math.BigDecimal;
import java.util.Optional;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mangle.retailshopapp.recharge.model.RcVendorOperatorMap;
import com.mangle.retailshopapp.recharge.repo.RcVendorOperatorMapRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code A1TopupGateway} against the REAL sandbox over the real network —
 * design-vendor-gateway.md §7 step 4: "real, repeatable, no-money-moves
 * testing for every outcome this design has to handle, including Pending."
 *
 * <p>⚠ <b>SKIPPED, NOT FAILED, WHEN {@code A1TOPUP_API_TOKEN} ISN'T SET.</b>
 * Unlike {@code ContainerGateTest} (a dev-machine resource every session can
 * reasonably have), a vendor sandbox credential is the owner's own — most
 * sessions and CI runs will never have it, and that must not fail the build.
 * {@code Assumptions.assumeTrue} is JUnit 5's documented mechanism for
 * exactly this: the test reports SKIPPED with a clear reason rather than
 * either failing or silently passing.
 *
 * <p>Uses {@code DISHTV -> DTV}, §1's own confirmed mapping, not a real
 * {@code rc_vendor_operator_map} row — this test is about the HTTP contract,
 * not production data (step 2's open item on the other four operators is
 * unrelated to whether this adapter speaks A1Topup's protocol correctly).
 */
@DisplayName("A1TopupGateway against the real A1Topup sandbox (skipped without a token)")
class A1TopupGatewaySandboxTest {

    private A1TopupGateway gateway;

    @BeforeEach
    void setUp() {
        String token = System.getenv("A1TOPUP_API_TOKEN");
        Assumptions.assumeTrue(token != null && !token.isBlank(),
                "A1TOPUP_API_TOKEN not set - skipping real-sandbox test. "
                        + "Set it as an environment variable to run this against "
                        + "https://business.a1topup.com/sandbox for real.");

        RcVendorOperatorMapRepository operatorMap = mock(RcVendorOperatorMapRepository.class);
        RcVendorOperatorMap dishtv = new RcVendorOperatorMap();
        dishtv.setVendorCode("A1TOPUP_API");
        dishtv.setOperatorCode("DISHTV");
        dishtv.setVendorOperatorCode("DTV");
        when(operatorMap.findByVendorCodeAndOperatorCode(anyString(), anyString()))
                .thenReturn(Optional.of(dishtv));

        gateway = new A1TopupGateway(new RestTemplate(), operatorMap, new ObjectMapper(),
                "https://business.a1topup.com/sandbox", token);
    }

    @Test
    @DisplayName("digit 0-6: the real sandbox confirms Success synchronously")
    void realSandboxSuccess() {
        GatewayResult result = gateway.submit(request("0271234561"));
        assertEquals(GatewayOutcome.SUCCESS, result.outcome(), "raw: " + result);
        assertNotNull(result.vendorTxId());
    }

    @Test
    @DisplayName("digit 9: the real sandbox confirms Failure synchronously")
    void realSandboxFailure() {
        GatewayResult result = gateway.submit(request("0271234569"));
        assertEquals(GatewayOutcome.FAILURE, result.outcome(), "raw: " + result);
    }

    @Test
    @DisplayName("⚠ digit 7/8: the real sandbox confirms Pending on submit — this is the ONLY "
            + "way v1 can exercise the Pending path at all, with no webhook (§5)")
    void realSandboxPending() {
        GatewayResult result = gateway.submit(request("0271234568"));
        assertEquals(GatewayOutcome.PENDING, result.outcome(), "raw: " + result);
    }

    @Test
    @DisplayName("the real token resolves to a real balance number")
    void realSandboxBalance() {
        BigDecimal balance = gateway.balance();
        assertNotNull(balance, "a valid token should get a parseable balance back");
    }

    private static GatewaySubmitRequest request(String targetNumber) {
        return new GatewaySubmitRequest("DISHTV", targetNumber, new BigDecimal("10.00"),
                "SANDBOXTEST" + System.nanoTime());
    }
}
