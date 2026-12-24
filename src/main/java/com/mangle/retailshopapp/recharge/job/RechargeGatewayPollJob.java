package com.mangle.retailshopapp.recharge.job;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.mangle.retailshopapp.recharge.model.RcRecharge;
import com.mangle.retailshopapp.recharge.repo.RcRechargeRepository;
import com.mangle.retailshopapp.recharge.service.RechargeGatewayService;

/**
 * The background poll — one of §5.1's two cadences, the one that covers
 * everything the foreground poll can't: a recharge set aside, a closed
 * browser tab, or any {@code PENDING} row nobody is actively watching.
 *
 * <p>Vendor-agnostic at the call site, same as {@link RechargeGatewayService}
 * itself — this sweeps every {@code PENDING} row regardless of which vendor,
 * calling {@code checkStatus()} once per row. The foreground cadence (poll
 * every few seconds while a specific recharge's screen is open) is the
 * {@code POST .../check-status} endpoint being called repeatedly by the
 * client — {@code shop-web}'s job, not this class's.
 *
 * <p>⚠ {@code @Profile("!test")}: the full `@SpringBootTest` context (e.g.
 * {@code RechargeSecurityTest}, {@code @ActiveProfiles("test")}) would
 * otherwise schedule this against H2 with nothing seeded — harmless, but
 * pointless background noise in a short-lived test context. Every other
 * profile (local/container/rehearsal/prod) runs it normally.
 */
@Component
@Profile("!test")
public class RechargeGatewayPollJob {

    private static final Logger log = LoggerFactory.getLogger(RechargeGatewayPollJob.class);

    private final RcRechargeRepository recharges;
    private final RechargeGatewayService gateway;
    private final Clock clock;

    public RechargeGatewayPollJob(RcRechargeRepository recharges, RechargeGatewayService gateway,
                                  Clock clock) {
        this.recharges = recharges;
        this.gateway = gateway;
        this.clock = clock;
    }

    /**
     * Every minute and a half (§5.1.2: "every minute or two"). Each row's
     * {@code checkStatus()} call is independent — one row throwing
     * unexpectedly must not stop the sweep from reaching the rest, the same
     * resilience principle {@link RechargeGatewayService#submitAll} already
     * applies to the settle-time path.
     */
    @Scheduled(fixedDelay = 90_000, initialDelay = 90_000)
    public void sweep() {
        LocalDateTime cutoff = LocalDateTime.now(clock)
                .minusMinutes(RechargeGatewayService.PENDING_AUTO_POLL_CUTOFF_MINUTES);
        List<RcRecharge> pollable = recharges.findPollablePending(cutoff);
        if (pollable.isEmpty()) {
            return;
        }

        log.debug("Background poll sweeping {} PENDING recharge(s)", pollable.size());
        for (RcRecharge recharge : pollable) {
            try {
                gateway.checkStatus(recharge.getRechargeId());
            } catch (RuntimeException e) {
                log.error("Background poll failed unexpectedly for recharge {}; it stays PENDING "
                        + "and will be retried next sweep", recharge.getRechargeId(), e);
            }
        }
    }
}
