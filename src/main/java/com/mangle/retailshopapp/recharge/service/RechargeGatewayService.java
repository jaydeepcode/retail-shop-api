package com.mangle.retailshopapp.recharge.service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.mangle.retailshopapp.apierror.RechargeNotFound;
import com.mangle.retailshopapp.recharge.domain.RechargeStatus;
import com.mangle.retailshopapp.recharge.gateway.GatewayResult;
import com.mangle.retailshopapp.recharge.gateway.GatewaySubmitRequest;
import com.mangle.retailshopapp.recharge.gateway.RechargeGateway;
import com.mangle.retailshopapp.recharge.model.RcRecharge;
import com.mangle.retailshopapp.recharge.model.RcVendor;
import com.mangle.retailshopapp.recharge.model.RcVendorCallLog;
import com.mangle.retailshopapp.recharge.repo.RcRechargeRepository;
import com.mangle.retailshopapp.recharge.repo.RcVendorCallLogRepository;
import com.mangle.retailshopapp.recharge.repo.RcVendorRepository;

/**
 * Drives a recharge through {@code submit()}/{@code checkStatus()} and applies
 * whatever the gateway said (design-vendor-gateway.md §7 step 3, §5.1).
 *
 * <p>⚠ <b>NEITHER PUBLIC METHOD IS {@code @Transactional}, AND THAT IS THE
 * POINT.</b> §4.3's rule — no external I/O inside a transactional method — has
 * to hold the moment a real HTTP adapter replaces the fake one, so the shape
 * is built correctly now rather than retrofitted later: each method reads
 * just enough to decide whether to call the gateway, calls it OUTSIDE any
 * transaction, then hands the result to {@link #applyOutcome}, which is the
 * only transactional step and does no I/O of its own beyond the database.
 *
 * <p>{@link #submitAll} is what {@code RechargeController#settle} calls
 * immediately after {@code RechargeSettlementService.settle()}'s own
 * transaction has already committed (§4.3, §7 step 5) — never from inside
 * it. The common case needs no polling at all: a vendor that resolves
 * synchronously (§5.0) means the same HTTP response that took the payment
 * already reflects {@code COMPLETED}/{@code FAILED}.
 */
@Service
public class RechargeGatewayService {

    private static final Logger log = LoggerFactory.getLogger(RechargeGatewayService.class);

    /**
     * Decided 2026-12-22 (§5.1, §6.2): both poll cadences stop automatically
     * once a recharge has been {@code PENDING} this long — A1Topup's own
     * sandbox norm is ~1 minute (§1), so anything still unresolved an hour
     * later is an anomaly generic re-polling isn't fixing on its own. The
     * SAME threshold is also when the row joins {@code GET .../failures}'s
     * worklist (§5.1's "the row also surfaces... regardless of whether
     * staff is still looking at it") — one number, two consumers
     * ({@link com.mangle.retailshopapp.recharge.job.RechargeGatewayPollJob}
     * and {@code RechargeController#failures}), so they cannot drift apart.
     */
    public static final long PENDING_AUTO_POLL_CUTOFF_MINUTES = 60;

    private final RcRechargeRepository recharges;
    private final RcVendorRepository vendors;
    private final RcVendorCallLogRepository callLog;
    private final RechargeFulfilmentService fulfilment;
    private final Map<String, RechargeGateway> gatewaysByVendorCode;
    private final Clock clock;

    public RechargeGatewayService(RcRechargeRepository recharges, RcVendorRepository vendors,
                                  RcVendorCallLogRepository callLog,
                                  RechargeFulfilmentService fulfilment,
                                  Map<String, RechargeGateway> gatewaysByVendorCode,
                                  Clock clock) {
        this.recharges = recharges;
        this.vendors = vendors;
        this.callLog = callLog;
        this.fulfilment = fulfilment;
        this.gatewaysByVendorCode = gatewaysByVendorCode;
        this.clock = clock;
    }

    /**
     * {@link #submit} for every line a settle just created, called from
     * OUTSIDE the settle transaction. ⚠ NEVER LETS ONE LINE'S FAILURE HIDE
     * THE PAYMENT: a slow, failed, or unreachable vendor call degrades
     * gracefully to the fully-manual experience for that one line rather
     * than threatening a response for money already taken and already
     * committed (§4.3) — so an unexpected exception from {@link #submit}
     * itself (not a {@link com.mangle.retailshopapp.recharge.gateway.GatewayResult},
     * which this class's gateways never throw as an exception, but
     * something genuinely unexpected, e.g. a lock timeout) is caught and
     * logged, and that one line is returned unchanged rather than losing
     * the whole response.
     */
    public List<RcRecharge> submitAll(List<RcRecharge> justSettled) {
        return justSettled.stream()
                .map(r -> {
                    try {
                        return submit(r.getRechargeId());
                    } catch (RuntimeException e) {
                        log.error("submit() failed unexpectedly for recharge {}; leaving it "
                                + "AWAITING_RECHARGE for manual handling", r.getRechargeId(), e);
                        return r;
                    }
                })
                .toList();
    }

    /**
     * Submits an {@code AWAITING_RECHARGE} row to its route's vendor, if one
     * exists. A no-op — the row stays {@code AWAITING_RECHARGE}, fully manual —
     * when there is no active, poll-capable {@code rc_vendor} row for this
     * route, or no adapter bean is registered for it (e.g. the real adapter
     * does not exist yet).
     *
     * <p>Also a no-op, rather than a second vendor call, if the row is not
     * {@code AWAITING_RECHARGE} any more — §4's rule that {@code submit()} is
     * never issued twice for the same recharge. A row already {@code PENDING}
     * is {@link #checkStatus}'s job, not this method's.
     */
    public RcRecharge submit(int rechargeId) {
        RcRecharge recharge = findOrThrow(rechargeId);
        if (recharge.getStatusCode() != RechargeStatus.AWAITING_RECHARGE) {
            return recharge;
        }

        Optional<RcVendor> vendor = eligibleVendor(recharge.getRouteCode());
        if (vendor.isEmpty()) {
            return recharge;
        }
        RechargeGateway gateway = gatewaysByVendorCode.get(vendor.get().getVendorCode());
        if (gateway == null) {
            return recharge;
        }

        GatewayResult result = gateway.submit(new GatewaySubmitRequest(
                recharge.getOperatorCode(), recharge.getTargetNumber(), recharge.getAmount(),
                orderIdFor(recharge)));

        return applyOutcome(rechargeId, vendor.get(), "SUBMIT", result);
    }

    /**
     * Asks the vendor again for a {@code PENDING} row's outcome. A no-op if the
     * row is not {@code PENDING} any more — it already resolved, by poll or by
     * staff override, and the two racing is exactly what {@code markCompleted}/
     * {@code markFailed}'s own idempotent-replay already handles for free
     * (§5.2).
     */
    public RcRecharge checkStatus(int rechargeId) {
        RcRecharge recharge = findOrThrow(rechargeId);
        if (recharge.getStatusCode() != RechargeStatus.PENDING) {
            return recharge;
        }

        Optional<RcVendor> vendor = eligibleVendor(recharge.getRouteCode());
        if (vendor.isEmpty()) {
            return recharge;
        }
        RechargeGateway gateway = gatewaysByVendorCode.get(vendor.get().getVendorCode());
        if (gateway == null) {
            return recharge;
        }

        GatewayResult result = gateway.checkStatus(orderIdFor(recharge));
        return applyOutcome(rechargeId, vendor.get(), "STATUS_POLL", result);
    }

    /**
     * The only transactional step: logs the call, then routes the outcome
     * through the one state-machine entry point each case already has.
     * {@code VENDOR_ERROR} and {@code PENDING} never reach
     * {@link RechargeFulfilmentService#markCompleted} — see its javadoc and
     * §4.2.1 for why that is guaranteed by construction, not by this
     * {@code switch} alone.
     */
    private RcRecharge applyOutcome(int rechargeId, RcVendor vendor, String callType,
                                     GatewayResult result) {
        LocalDateTime now = LocalDateTime.now(clock);
        callLog.save(RcVendorCallLog.of(rechargeId, vendor.getVendorCode(), callType, now, result));

        return switch (result.outcome()) {
            case SUCCESS -> fulfilment.markCompleted(rechargeId, result.vendorTxId(), null, null);
            case FAILURE -> fulfilment.markFailed(rechargeId, result.vendorMessage(), null);
            case PENDING -> fulfilment.markPending(rechargeId, result.vendorTxId(),
                    result.vendorStatus(), result.vendorMessage(), now);
            case VENDOR_ERROR -> fulfilment.recordVendorFault(rechargeId, result.vendorMessage(), now);
        };
    }

    private Optional<RcVendor> eligibleVendor(String routeCode) {
        return vendors.findByRouteCodeAndActiveTrueAndSupportsPollTrue(routeCode);
    }

    /**
     * Our own order reference, never the vendor's (§4) — the recharge's own
     * primary key, so a poll resolves back to one row with no lookup table.
     */
    private static String orderIdFor(RcRecharge recharge) {
        return "RCHG" + recharge.getRechargeId();
    }

    private RcRecharge findOrThrow(int rechargeId) {
        return recharges.findById(rechargeId)
                .orElseThrow(() -> new RechargeNotFound(rechargeId));
    }
}
