package com.mangle.retailshopapp.recharge.service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;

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
 * <p>Not yet wired into {@code POST /recharge/transactions} or any scheduler —
 * that is step 5's job (the poll job and the {@code check-status} endpoint).
 * This class is callable and fully tested end-to-end against the fake adapter
 * on its own, which is this step's actual scope.
 */
@Service
public class RechargeGatewayService {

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
