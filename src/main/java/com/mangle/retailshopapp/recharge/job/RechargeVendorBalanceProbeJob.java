package com.mangle.retailshopapp.recharge.job;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.mangle.retailshopapp.recharge.gateway.RechargeGateway;
import com.mangle.retailshopapp.recharge.model.RcVendor;
import com.mangle.retailshopapp.recharge.model.RcVendorCallLog;
import com.mangle.retailshopapp.recharge.repo.RcVendorCallLogRepository;
import com.mangle.retailshopapp.recharge.repo.RcVendorRepository;

/**
 * The balance health probe (design-vendor-gateway.md §5.3, §7 step 6) —
 * a standing, nameable health fact about the A1Topup CONNECTION, logged as a
 * {@code BALANCE_PROBE} row in {@code rc_vendor_call_log} on a schedule,
 * independent of whether anyone is recharging.
 *
 * <p>⚠ <b>CANNOT DETECT AN IP-WHITELIST FAULT AT ALL — found 2026-12-25,
 * narrower than §5.3's own framing, which led with exactly that example.</b>
 * A1Topup's IP whitelist restriction applies to the submit (POST) call only;
 * {@code balance()} is a GET and works whether or not the caller's IP is
 * whitelisted. So this probe can catch a genuinely bad/expired token
 * ({@code AUTH}) or an outright outage ({@code NETWORK}/{@code VENDOR_DOWN}),
 * but "the relay's IP fell off the whitelist" — specifically named in §5.3 as
 * the motivating case — will never show up here; it only ever surfaces when
 * a real {@code submit()} is attempted and fails. This is a vendor-imposed
 * limit, not something this codebase controls, and no amount of widening
 * {@code balance()}'s return type fixes it.
 *
 * <p>⚠ <b>HAS NO REAL-TIME OPERATIONAL EFFECT TODAY, AND THAT IS HONEST, NOT
 * A BUG.</b> Nothing reads what this job writes — there is no flag any other
 * code checks before offering the automatic path (that half of §5.3 is a
 * {@code shop-web} concern, out of scope here), and no backend logic
 * consults the latest probe before attempting a real {@code submit()}/
 * {@code checkStatus()} either. A failing probe and a failing real sale
 * discover the same outage independently, on their own schedules; the probe
 * does not make the sale fail faster or avoid a doomed attempt. Its only
 * value right now is the historical record in {@code rc_vendor_call_log} —
 * "was A1Topup down at 2pm" is answerable after the fact. Making it matter
 * in real time (e.g. {@code RechargeGatewayService} skipping straight to the
 * manual fallback when the latest probe is unhealthy) is a real, separate
 * enhancement, not implied by this job's existence.
 *
 * <p>Also coarser than §5.3's own framing for a second reason:
 * {@link RechargeGateway#balance} returns a bare, nullable {@code BigDecimal}
 * per the original interface design, not a categorised result — so even
 * within what it CAN detect, this probe only tells SUCCESS from FAILURE,
 * logged as {@code VENDOR_ERROR}/{@code UNKNOWN}, not which of
 * {@code AUTH}/{@code NETWORK}/{@code VENDOR_DOWN} it was.
 */
@Component
@Profile("!test")
public class RechargeVendorBalanceProbeJob {

    private static final Logger log = LoggerFactory.getLogger(RechargeVendorBalanceProbeJob.class);

    private final RcVendorRepository vendors;
    private final RcVendorCallLogRepository callLog;
    private final Map<String, RechargeGateway> gatewaysByVendorCode;
    private final Clock clock;

    public RechargeVendorBalanceProbeJob(RcVendorRepository vendors,
                                         RcVendorCallLogRepository callLog,
                                         Map<String, RechargeGateway> gatewaysByVendorCode,
                                         Clock clock) {
        this.vendors = vendors;
        this.callLog = callLog;
        this.gatewaysByVendorCode = gatewaysByVendorCode;
        this.clock = clock;
    }

    /**
     * Every five minutes, independent of recharge volume — "every few
     * minutes" per §5.3; a balance figure does not change fast enough to
     * need the poll job's 90-second cadence.
     */
    @Scheduled(fixedDelay = 300_000, initialDelay = 300_000)
    public void probe() {
        List<RcVendor> active = vendors.findByActiveTrue();
        for (RcVendor vendor : active) {
            RechargeGateway gateway = gatewaysByVendorCode.get(vendor.getVendorCode());
            if (gateway == null) {
                continue;
            }
            try {
                BigDecimal balance = gateway.balance();
                callLog.save(RcVendorCallLog.ofBalanceProbe(
                        vendor.getVendorCode(), LocalDateTime.now(clock), balance));
                if (balance == null) {
                    log.warn("Balance probe failed for vendor {} - see rc_vendor_call_log",
                            vendor.getVendorCode());
                }
            } catch (RuntimeException e) {
                log.error("Balance probe threw unexpectedly for vendor {}; one vendor's fault "
                        + "must not stop the others from being probed", vendor.getVendorCode(), e);
            }
        }
    }
}
