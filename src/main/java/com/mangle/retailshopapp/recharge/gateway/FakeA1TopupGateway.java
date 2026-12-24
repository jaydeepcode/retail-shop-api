package com.mangle.retailshopapp.recharge.gateway;

import java.math.BigDecimal;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.mangle.retailshopapp.recharge.repo.RcVendorOperatorMapRepository;

/**
 * A no-op stand-in for A1Topup's real HTTP API, built and tested before any
 * real network client exists (design-vendor-gateway.md §7 step 3).
 *
 * <p>Mirrors A1Topup's own sandbox contract exactly (§1): the last digit of
 * the target number deterministically drives the outcome — 0-6 immediate
 * {@code Success}, 9 immediate {@code Failure}, 7 {@code Pending} then
 * {@code Failure}, 8 {@code Pending} then {@code Success}. Unlike the real
 * sandbox, resolution on {@link #checkStatus} is immediate rather than
 * ~1 minute later — the point of this class is exercising the
 * submit→PENDING→checkStatus→resolve MECHANICS deterministically and fast,
 * not reproducing the real sandbox's timing (step 4's job, against the actual
 * sandbox).
 *
 * <p>{@value #VENDOR_ERROR_SENTINEL} is a test-only hook with no equivalent in
 * A1Topup's real contract: every digit 0-9 is already claimed by the table
 * above, so a {@code VENDOR_ERROR} (a connectivity/auth fault, never a
 * recharge outcome) needs its own trigger to be exercisable through this fake
 * at all.
 *
 * <p>{@code @Profile("!prod")}: this is explicitly a stand-in, never meant to
 * answer for a real vendor. Step 4's {@code A1TopupGateway} will carry the
 * same bean name ({@value #VENDOR_CODE}) so exactly one of the two is ever on
 * the classpath's active profile at a time, with no {@code if} anywhere
 * choosing between them.
 *
 * <p>Added when wiring {@code submit()} into the live settlement flow (§7
 * step 5): this fake now ALSO consults {@code rc_vendor_operator_map},
 * matching {@code A1TopupGateway}'s own gate. Without it, this fake would
 * resolve any operator deterministically by target number regardless of
 * whether it is actually mapped, while the real adapter refuses an unmapped
 * one with {@code CONFIG}. Since {@code rc_vendor_operator_map} has zero
 * rows as of this step, that mismatch would have made auto-submit silently
 * resolve every A1TOPUP-routed sale across the entire existing test suite
 * the moment it was wired in. Matching the real gate here is what makes
 * that wiring a safe no-op until real mappings exist, in test environments
 * exactly as in production.
 */
@Component(FakeA1TopupGateway.VENDOR_CODE)
@Profile("!prod")
public class FakeA1TopupGateway implements RechargeGateway {

    public static final String VENDOR_CODE = "A1TOPUP_API";

    /** Test-only: no digit is free in the real sandbox's own table (§1). */
    public static final String VENDOR_ERROR_SENTINEL = "0000000000";

    private static final BigDecimal FAKE_BALANCE = new BigDecimal("50000.00");

    private final RcVendorOperatorMapRepository operatorMap;

    /**
     * {@code orderId -> the outcome checkStatus will resolve to}. Keyed by OUR
     * OWN order id, never the vendor's txid — A1Topup's real status poll is
     * {@code GET /recharge/status?token=&orderid=&format=json} (§1): the
     * caller always asks about an order by the id it gave, not by whatever the
     * vendor assigned back.
     */
    private final Map<String, GatewayOutcome> pendingResolutions = new ConcurrentHashMap<>();

    public FakeA1TopupGateway(RcVendorOperatorMapRepository operatorMap) {
        this.operatorMap = operatorMap;
    }

    @Override
    public GatewayResult submit(GatewaySubmitRequest request) {
        if (operatorMap.findByVendorCodeAndOperatorCode(VENDOR_CODE, request.operatorCode()).isEmpty()) {
            return GatewayResult.vendorError(
                    "No A1Topup operator mapping for " + request.operatorCode()
                            + " (rc_vendor_operator_map)", "CONFIG");
        }

        String number = request.targetNumber();
        if (VENDOR_ERROR_SENTINEL.equals(number)) {
            return GatewayResult.vendorError(
                    "Fake adapter: simulated vendor outage (test sentinel number)", "UNKNOWN");
        }

        String vendorTxId = "FAKE-" + request.orderId();
        int lastDigit = lastDigitOf(number);

        if (lastDigit <= 6) {
            return GatewayResult.success(vendorTxId, "Success");
        }
        if (lastDigit == 9) {
            return GatewayResult.failure(vendorTxId, "Failure", "Fake: declined (sandbox digit 9)");
        }

        // 7 -> Pending then Failure; 8 -> Pending then Success (§1's table).
        pendingResolutions.put(request.orderId(), lastDigit == 7 ? GatewayOutcome.FAILURE : GatewayOutcome.SUCCESS);
        return GatewayResult.pending(vendorTxId, "Pending");
    }

    @Override
    public GatewayResult checkStatus(String orderId) {
        String vendorTxId = "FAKE-" + orderId;
        GatewayOutcome resolved = pendingResolutions.get(orderId);
        if (resolved == null) {
            // Not one of this fake's own PENDING orders — most likely a
            // synchronously-resolved submit being polled anyway, which the real
            // vendor would just re-confirm. Answer the same way rather than
            // inventing a fault for a question that was never pending.
            return GatewayResult.success(vendorTxId, "Success");
        }
        return resolved == GatewayOutcome.SUCCESS
                ? GatewayResult.success(vendorTxId, "Success")
                : GatewayResult.failure(vendorTxId, "Failure", "Fake: resolved to failure (sandbox digit 7)");
    }

    @Override
    public BigDecimal balance() {
        return FAKE_BALANCE;
    }

    private static int lastDigitOf(String number) {
        String digits = number.replaceAll("\\D", "");
        if (digits.isEmpty()) {
            throw new IllegalArgumentException("no digits in target number: " + number);
        }
        return digits.charAt(digits.length() - 1) - '0';
    }
}
