package com.mangle.retailshopapp.recharge.gateway;

import java.math.BigDecimal;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mangle.retailshopapp.recharge.repo.RcVendorOperatorMapRepository;

/**
 * The real A1Topup adapter (design-vendor-gateway.md §1, §7 step 4). Against
 * the sandbox in every profile but {@code prod} — see
 * {@code a1topup.api.base-url}'s own comment in {@code application.properties}
 * — and against the live endpoint only there, where this is the sole bean
 * claiming the {@value FakeA1TopupGateway#VENDOR_CODE} name
 * ({@link FakeA1TopupGateway} takes every other profile).
 *
 * <p>⚠ <b>NO METHOD THROWS.</b> {@link RechargeGateway}'s contract is explicit
 * about this: every fault — a timeout, a 5xx, an ad hoc rejection string
 * instead of JSON — is caught here and translated into
 * {@link GatewayResult#vendorError}, never left to escape as an exception the
 * caller has to interpret.
 *
 * <p><b>The ad hoc error vocabulary (§1) is not one shape.</b> A1Topup's docs
 * give two different kinds of "something went wrong":
 * <ul>
 *   <li>The WHOLE response body is a plain string — {@code "Authentication
 *       fail!"}, {@code "Paramenter is missing"} [sic], {@code "Error Code :
 *       1001"} (bad operator code), {@code "Minimum amount 10 INR"},
 *       {@code "Unauthorised Access"}. Nothing was genuinely attempted — these
 *       are {@link GatewayOutcome#VENDOR_ERROR}, categorised by
 *       {@link #categorise}.
 *   <li>A genuine JSON reply with {@code "status":"Failure"} and {@code opid}
 *       carrying WHY (Low Balance, Operator Down, Service Unavailable, Invalid
 *       IP x.x.x.x) — the recharge was attempted and it failed, which is
 *       {@link GatewayOutcome#FAILURE}, not an error at all.
 * </ul>
 * Confusing the two would turn an integration fault into a wave of
 * wrongly-refunded sales, or a real failure into a silent non-event (§3).
 *
 * <p>⚠ <b>THE EXACT STRING-&gt;{@code ERROR_CATEGORY} MAPPING IS THIS
 * ADAPTER'S OWN JUDGMENT CALL, NOT A TABLE §1 GIVES VERBATIM.</b> The design
 * doc lists the ad hoc strings but never assigns each one a category — see
 * {@link #categorise}'s own javadoc for the reasoning, and
 * design-vendor-gateway.md §12.4 for the call recorded in the build log.
 */
@Component(FakeA1TopupGateway.VENDOR_CODE)
@Profile("prod")
public class A1TopupGateway implements RechargeGateway {

    private static final Logger log = LoggerFactory.getLogger(A1TopupGateway.class);

    /** This shop's own route for A1Topup — V44 seeds {@code rc_vendor} with this. */
    static final String VENDOR_CODE = FakeA1TopupGateway.VENDOR_CODE;

    private final RestTemplate restTemplate;
    private final RcVendorOperatorMapRepository operatorMap;
    private final ObjectMapper json;
    private final String baseUrl;
    private final String token;

    public A1TopupGateway(RestTemplate restTemplate, RcVendorOperatorMapRepository operatorMap,
                          ObjectMapper json,
                          @Value("${a1topup.api.base-url}") String baseUrl,
                          @Value("${a1topup.api.token}") String token) {
        this.restTemplate = restTemplate;
        this.operatorMap = operatorMap;
        this.json = json;
        this.baseUrl = baseUrl;
        this.token = token;
    }

    @Override
    public GatewayResult submit(GatewaySubmitRequest request) {
        Optional<com.mangle.retailshopapp.recharge.model.RcVendorOperatorMap> mapping =
                operatorMap.findByVendorCodeAndOperatorCode(VENDOR_CODE, request.operatorCode());
        if (mapping.isEmpty()) {
            // §3: an unknown-operator-code rejection means rc_vendor_operator_map
            // has a wrong or missing row — systemic, not a one-off, hence CONFIG.
            return GatewayResult.vendorError(
                    "No A1Topup operator mapping for " + request.operatorCode()
                            + " (rc_vendor_operator_map)", "CONFIG");
        }

        // circlecode is NEVER omitted: A1Topup's own API definition wants "0"
        // for "no circle", not a missing param — confirmed with the owner
        // 2026-12-24. An omitted query param and an explicit 0 are not
        // guaranteed to be treated the same server-side, so this is not
        // cosmetic.
        String circleCode = mapping.get().getVendorCircleCode();
        UriComponentsBuilder uri = UriComponentsBuilder.fromHttpUrl(baseUrl + "/api")
                .queryParam("token", token)
                .queryParam("operatorcode", mapping.get().getVendorOperatorCode())
                .queryParam("number", request.targetNumber())
                .queryParam("amount", request.amount())
                .queryParam("orderid", request.orderId())
                .queryParam("circlecode", circleCode == null ? "0" : circleCode)
                .queryParam("format", "json");

        return call(uri.toUriString());
    }

    @Override
    public GatewayResult checkStatus(String orderId) {
        String uri = UriComponentsBuilder.fromHttpUrl(baseUrl + "/status")
                .queryParam("token", token)
                .queryParam("orderid", orderId)
                .queryParam("format", "json")
                .toUriString();
        return call(uri);
    }

    @Override
    public BigDecimal balance() {
        try {
            String uri = UriComponentsBuilder.fromHttpUrl(baseUrl + "/balance")
                    .queryParam("token", token)
                    .toUriString();
            String body = restTemplate.getForObject(uri, String.class);
            return new BigDecimal(body.trim());
        } catch (RestClientException | NumberFormatException | NullPointerException e) {
            log.warn("A1Topup balance probe failed: {}", e.getMessage());
            // Best-effort (§3) — a failed probe is the balance health job's
            // problem (§5.3), not something this method synthesizes a number for.
            return null;
        }
    }

    private GatewayResult call(String uri) {
        String body;
        try {
            body = restTemplate.getForObject(uri, String.class);
        } catch (ResourceAccessException e) {
            // Timeout, DNS, connection refused - "the internet's down" (§4.1).
            return GatewayResult.vendorError("A1Topup unreachable: " + e.getMessage(), "NETWORK");
        } catch (RestClientException e) {
            // A non-2xx from the vendor's own infrastructure (5xx and similar).
            return GatewayResult.vendorError("A1Topup error: " + e.getMessage(), "VENDOR_DOWN");
        }

        if (body == null || body.isBlank()) {
            return GatewayResult.vendorError("A1Topup returned an empty response", "UNKNOWN");
        }

        JsonNode node = tryParseJson(body);
        if (node == null) {
            // The whole body is one of §1's ad hoc rejection strings - nothing
            // was genuinely attempted (§3's "hard rejection" flavor).
            return GatewayResult.vendorError(body.trim(), categorise(body));
        }

        String status = textOrNull(node, "status");
        String txid = textOrNull(node, "txid");
        String opid = textOrNull(node, "opid");

        if ("Success".equalsIgnoreCase(status)) {
            return GatewayResult.success(txid, status);
        }
        if ("Pending".equalsIgnoreCase(status)) {
            return GatewayResult.pending(txid, status);
        }
        if ("Failure".equalsIgnoreCase(status)) {
            // opid carries the real reason here - Low Balance, Operator Down,
            // Service Unavailable, Invalid IP x.x.x.x (§1). A genuine recharge
            // outcome, never a VENDOR_ERROR.
            return GatewayResult.failure(txid, status, opid);
        }

        return GatewayResult.vendorError(
                "A1Topup returned an unrecognised status: " + body, "UNKNOWN");
    }

    private JsonNode tryParseJson(String body) {
        try {
            JsonNode node = json.readTree(body);
            return node.has("status") ? node : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    /**
     * Buckets §1's ad hoc rejection strings into {@code rc_vendor_call_log}'s
     * {@code ERROR_CATEGORY} vocabulary. ⚠ This mapping is inferred from the
     * STRINGS §1 lists, not specified by the design doc field-by-field — see
     * the class javadoc. Kept to only the categories something downstream
     * acts on differently (§4.1's own reasoning for why the enum is this
     * coarse), not a growing enumeration of every exact vendor phrase.
     */
    private static String categorise(String body) {
        String lower = body.toLowerCase();
        if (lower.contains("auth") || lower.contains("unauthoris") || lower.contains("unauthoriz")) {
            return "AUTH";
        }
        if (lower.contains("ip")) {
            return "IP_WHITELIST";
        }
        if (lower.contains("paramenter") || lower.contains("parameter")
                || lower.contains("missing") || lower.contains("minimum amount")
                || lower.contains("error code")) {
            return "CONFIG";
        }
        return "UNKNOWN";
    }
}
