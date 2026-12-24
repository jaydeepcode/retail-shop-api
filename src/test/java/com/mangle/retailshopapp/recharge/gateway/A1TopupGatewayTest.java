package com.mangle.retailshopapp.recharge.gateway;

import java.math.BigDecimal;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mangle.retailshopapp.recharge.model.RcVendorOperatorMap;
import com.mangle.retailshopapp.recharge.repo.RcVendorOperatorMapRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@code A1TopupGateway} against a mocked {@code RestTemplate} — no network,
 * no Spring context. Covers §1's two distinct error shapes (an ad hoc
 * rejection string as the whole body, vs. a genuine {@code Failure} JSON
 * reply) and the operator-mapping lookup this adapter owns.
 *
 * <p>Real-sandbox coverage (actually exercising §1's last-digit table over
 * the network) lives in {@code A1TopupGatewaySandboxTest}, gated on
 * {@code A1TOPUP_API_TOKEN} being set.
 */
@DisplayName("A1TopupGateway against a mocked RestTemplate")
class A1TopupGatewayTest {

    private static final String BASE_URL = "https://business.a1topup.com/sandbox";

    private RestTemplate restTemplate;
    private RcVendorOperatorMapRepository operatorMap;
    private A1TopupGateway gateway;

    @BeforeEach
    void setUp() {
        restTemplate = mock(RestTemplate.class);
        operatorMap = mock(RcVendorOperatorMapRepository.class);
        gateway = new A1TopupGateway(restTemplate, operatorMap, new ObjectMapper(),
                BASE_URL, "a1t_test_token");

        RcVendorOperatorMap bsnl = new RcVendorOperatorMap();
        bsnl.setVendorCode("A1TOPUP_API");
        bsnl.setOperatorCode("BSNL");
        bsnl.setVendorOperatorCode("BR");
        when(operatorMap.findByVendorCodeAndOperatorCode("A1TOPUP_API", "BSNL"))
                .thenReturn(Optional.of(bsnl));

        RcVendorOperatorMap dishtv = new RcVendorOperatorMap();
        dishtv.setVendorCode("A1TOPUP_API");
        dishtv.setOperatorCode("DISHTV");
        dishtv.setVendorOperatorCode("DTV");
        dishtv.setVendorCircleCode("99");
        when(operatorMap.findByVendorCodeAndOperatorCode("A1TOPUP_API", "DISHTV"))
                .thenReturn(Optional.of(dishtv));

        when(operatorMap.findByVendorCodeAndOperatorCode(eq("A1TOPUP_API"), eq("UNMAPPED")))
                .thenReturn(Optional.empty());
    }

    @Test
    @DisplayName("a Success JSON reply maps to SUCCESS, carrying the vendor's own txid")
    void successJson() {
        when(restTemplate.getForObject(anyString(), eq(String.class))).thenReturn(
                "{\"txid\":\"A1T123\",\"status\":\"Success\",\"opid\":\"OK\"}");

        GatewayResult result = gateway.submit(request("BSNL"));

        assertEquals(GatewayOutcome.SUCCESS, result.outcome());
        assertEquals("A1T123", result.vendorTxId());
    }

    @Test
    @DisplayName("a Pending JSON reply maps to PENDING")
    void pendingJson() {
        when(restTemplate.getForObject(anyString(), eq(String.class))).thenReturn(
                "{\"txid\":\"A1T124\",\"status\":\"Pending\"}");

        GatewayResult result = gateway.submit(request("BSNL"));

        assertEquals(GatewayOutcome.PENDING, result.outcome());
    }

    @Test
    @DisplayName("⚠ a Failure JSON reply is a real outcome, never VENDOR_ERROR — opid carries why")
    void failureJsonIsARealOutcomeNotAnError() {
        when(restTemplate.getForObject(anyString(), eq(String.class))).thenReturn(
                "{\"txid\":\"A1T125\",\"status\":\"Failure\",\"opid\":\"Low Balance\"}");

        GatewayResult result = gateway.submit(request("BSNL"));

        assertEquals(GatewayOutcome.FAILURE, result.outcome());
        assertEquals("Low Balance", result.vendorMessage());
    }

    @Test
    @DisplayName("⚠ an ad hoc rejection string (the whole body) is VENDOR_ERROR, not FAILURE")
    void adHocRejectionStringIsVendorError() {
        when(restTemplate.getForObject(anyString(), eq(String.class)))
                .thenReturn("Authentication fail!");

        GatewayResult result = gateway.submit(request("BSNL"));

        assertEquals(GatewayOutcome.VENDOR_ERROR, result.outcome());
        assertEquals("AUTH", result.errorCategory());
        assertNull(result.vendorTxId(), "nothing was genuinely attempted");
    }

    @Test
    @DisplayName("each of §1's ad hoc strings lands in a sensible, non-UNKNOWN category")
    void errorCategoriesForKnownStrings() {
        assertCategory("Unauthorised Access", "AUTH");
        assertCategory("Paramenter is missing", "CONFIG");
        assertCategory("Error Code : 1001", "CONFIG");
        assertCategory("Minimum amount 10 INR", "CONFIG");
        assertCategory("Invalid IP 10.0.0.5", "IP_WHITELIST");
    }

    @Test
    @DisplayName("an unrecognised string still resolves to VENDOR_ERROR/UNKNOWN, never thrown")
    void unrecognisedStringIsUnknownNotThrown() {
        assertCategory("Something A1Topup never documented", "UNKNOWN");
    }

    @Test
    @DisplayName("⚠ a missing rc_vendor_operator_map row is CONFIG, and never calls the vendor at all")
    void missingOperatorMappingNeverCallsTheVendor() {
        GatewayResult result = gateway.submit(request("UNMAPPED"));

        assertEquals(GatewayOutcome.VENDOR_ERROR, result.outcome());
        assertEquals("CONFIG", result.errorCategory());
        verifyNoInteractions(restTemplate);
    }

    @Test
    @DisplayName("a timeout/DNS/connection failure is VENDOR_ERROR/NETWORK, never an exception out")
    void connectionFailureIsNetworkError() {
        when(restTemplate.getForObject(anyString(), eq(String.class)))
                .thenThrow(new ResourceAccessException("Connection timed out"));

        GatewayResult result = gateway.submit(request("BSNL"));

        assertEquals(GatewayOutcome.VENDOR_ERROR, result.outcome());
        assertEquals("NETWORK", result.errorCategory());
    }

    @Test
    @DisplayName("the submit URL carries token, our own orderid, and the VENDOR's operator code")
    void submitUrlCarriesVendorCodeNotOurs() {
        when(restTemplate.getForObject(anyString(), eq(String.class))).thenReturn(
                "{\"txid\":\"A1T1\",\"status\":\"Success\"}");

        gateway.submit(new GatewaySubmitRequest("BSNL", "9000000001",
                new BigDecimal("199.00"), "RCHG42"));

        ArgumentCaptor<String> uriCaptor = ArgumentCaptor.forClass(String.class);
        verify(restTemplate).getForObject(uriCaptor.capture(), eq(String.class));
        String uri = uriCaptor.getValue();
        assertTrue(uri.startsWith(BASE_URL + "/api?"));
        assertTrue(uri.contains("operatorcode=BR"), uri);
        assertTrue(uri.contains("orderid=RCHG42"), uri);
        assertTrue(uri.contains("token=a1t_test_token"), uri);
        assertTrue(uri.contains("number=9000000001"), uri);
    }

    @Test
    @DisplayName("⚠ circlecode is NEVER omitted: 0 when the mapping has none, never a missing param")
    void circleCodeIsZeroWhenAbsentNeverOmitted() {
        when(restTemplate.getForObject(anyString(), eq(String.class))).thenReturn(
                "{\"txid\":\"A1T2\",\"status\":\"Success\"}");

        gateway.submit(request("DISHTV"));
        gateway.submit(request("BSNL"));

        ArgumentCaptor<String> uriCaptor = ArgumentCaptor.forClass(String.class);
        verify(restTemplate, org.mockito.Mockito.times(2))
                .getForObject(uriCaptor.capture(), eq(String.class));
        assertTrue(uriCaptor.getAllValues().get(0).contains("circlecode=99"),
                "DISHTV's mapping has a circle code");
        assertTrue(uriCaptor.getAllValues().get(1).contains("circlecode=0"),
                "BSNL's mapping has none - A1Topup's own API wants an explicit 0, "
                        + "confirmed with the owner 2026-12-24, not a missing param");
    }

    @Test
    @DisplayName("checkStatus asks by OUR orderid, never a vendor txid")
    void checkStatusUsesOurOrderId() {
        when(restTemplate.getForObject(anyString(), eq(String.class))).thenReturn(
                "{\"txid\":\"A1T3\",\"status\":\"Success\"}");

        gateway.checkStatus("RCHG99");

        ArgumentCaptor<String> uriCaptor = ArgumentCaptor.forClass(String.class);
        verify(restTemplate).getForObject(uriCaptor.capture(), eq(String.class));
        assertTrue(uriCaptor.getValue().contains("orderid=RCHG99"));
        assertTrue(uriCaptor.getValue().startsWith(BASE_URL + "/status?"));
    }

    @Test
    @DisplayName("balance is best-effort: a failure returns null rather than throwing")
    void balanceIsBestEffort() {
        when(restTemplate.getForObject(anyString(), eq(String.class)))
                .thenThrow(new ResourceAccessException("down"));

        assertNull(gateway.balance());
    }

    @Test
    @DisplayName("balance parses the bare number A1Topup returns")
    void balanceParsesBareNumber() {
        when(restTemplate.getForObject(anyString(), eq(String.class))).thenReturn("12345.67");

        assertEquals(new BigDecimal("12345.67"), gateway.balance());
    }

    private void assertCategory(String body, String expectedCategory) {
        when(restTemplate.getForObject(anyString(), eq(String.class))).thenReturn(body);
        GatewayResult result = gateway.submit(request("BSNL"));
        assertEquals(GatewayOutcome.VENDOR_ERROR, result.outcome(), body);
        assertEquals(expectedCategory, result.errorCategory(), body);
    }

    private static GatewaySubmitRequest request(String operatorCode) {
        return new GatewaySubmitRequest(operatorCode, "9000000001", new BigDecimal("199.00"),
                "RCHG1");
    }
}
