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
 * catching a systemic fault before it hides inside individual sales.
 *
 * <p>{@code AUTH}, {@code IP_WHITELIST}, and {@code NETWORK} errors are
 * facts about the CONNECTION, not about any one recharge: a stale token or
 * a relay IP that fell off A1Topup's whitelist fails every subsequent
 * recharge on that route the same way until a person fixes it. This probe
 * calls {@code gateway.balance()} on a schedule, independent of whether
 * anyone is recharging, and logs it as a {@code BALANCE_PROBE} row in
 * {@code rc_vendor_call_log} — a standing, nameable fact rather than one
 * {@code VENDOR_ERROR} at a time scattered across otherwise-normal sales.
 *
 * <p>⚠ <b>DOES NOT YET FLIP A VISIBLE FLAG THE COUNTER SCREEN CHECKS</b> —
 * §5.3's "fall back to the fully-manual experience before offering the
 * automatic path" is a {@code shop-web} concern, out of scope for this
 * backend-only session (per the session brief). This job's own contribution
 * is the standing fact itself, in {@code rc_vendor_call_log}, ready for that
 * later session (or a future endpoint) to read — nothing here needs to
 * change to add that consumer.
 *
 * <p>⚠ <b>Coarser than §5.3's own framing.</b> {@link RechargeGateway#balance}
 * returns a bare, nullable {@code BigDecimal} per the original interface
 * design, not a categorised result — so this probe can tell SUCCESS from
 * FAILURE but not, today, {@code AUTH} from {@code NETWORK} from
 * {@code IP_WHITELIST} the way {@link RechargeGateway#submit} and
 * {@link RechargeGateway#checkStatus} can. Logged as {@code VENDOR_ERROR}/
 * {@code UNKNOWN} on any failure. Widening {@code balance()}'s return type
 * to carry a category is a reasonable follow-up if finer-grained alerting
 * is wanted later; not done here because nothing yet consumes the
 * distinction (see the point above).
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
