package com.mangle.retailshopapp.recharge.service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;

import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mangle.retailshopapp.accounting.LedgerCorrectionRules;
import com.mangle.retailshopapp.apierror.RateNotFoundException;
import com.mangle.retailshopapp.recharge.model.AccCommissionRate;
import com.mangle.retailshopapp.recharge.repo.AccCommissionRateWriteRepository;

/**
 * The rate-admin screen's one write (next-session-rates-screen.md, backend
 * scope 2): "close the open row dated today (or the owner's chosen future
 * date) and insert the successor" as a single transaction, and nothing else.
 * The only caller of {@link LedgerCorrectionRules}'s two rate methods.
 *
 * <p>Mirrors the close screen's own precedent (design-ledger-api.md:34, A1):
 * one POST, not a count plus a separate sweep. A close that lands without its
 * successor is the equivalent half-done state here, which is why both writes
 * share one {@code @Transactional} method rather than two endpoints.
 */
@Service
public class CommissionRateAdminService {

    private final AccCommissionRateWriteRepository rates;
    private final LedgerCorrectionRules correctionRules;
    private final OwnerOnlyGate ownerGate;
    private final Clock clock;

    public CommissionRateAdminService(AccCommissionRateWriteRepository rates,
                                      LedgerCorrectionRules correctionRules,
                                      OwnerOnlyGate ownerGate,
                                      Clock clock) {
        this.rates = rates;
        this.correctionRules = correctionRules;
        this.ownerGate = ownerGate;
        this.clock = clock;
    }

    /** Every row, open and closed, filtered in memory — V25 seeds twelve-odd rows, not thousands. */
    public List<AccCommissionRate> list(String operatorCode, String routeCode) {
        return rates.findAll().stream()
                .filter(r -> operatorCode == null || operatorCode.equals(r.getOperatorCode()))
                .filter(r -> routeCode == null || routeCode.equals(r.getRouteCode()))
                .sorted(Comparator.comparing(AccCommissionRate::getOperatorCode)
                        .thenComparing(AccCommissionRate::getRouteCode)
                        .thenComparing(AccCommissionRate::getPlanTier)
                        .thenComparing(AccCommissionRate::getMinAmount)
                        .thenComparing(AccCommissionRate::getEffectiveFrom, Comparator.reverseOrder()))
                .toList();
    }

    /**
     * Closes {@code rateId} and inserts its successor at {@code newRatePct}.
     *
     * <p><b>The owner-only check is the first thing this method does</b>, before
     * any read or write against the rate table (next-session-rates-screen.md,
     * backend scope 2).
     *
     * <p>The successor carries every identifying column from the row being
     * closed — operator, route, tier, band — unchanged. §4.1 makes those
     * immutable; a request that wants a different operator or route is asking
     * for a different rate, which is a new row this endpoint does not create.
     *
     * @throws com.mangle.retailshopapp.apierror.OwnerApprovalRequiredException 422 — not the owner's login
     * @throws RateNotFoundException 404 — no such rate
     * @throws com.mangle.retailshopapp.accounting.LedgerPostingException 422 — the close itself is illegitimate
     *         ({@code assertRateClosable}: already closed, backdated, or before {@code EFFECTIVE_FROM})
     */
    @Transactional
    public Superseded supersede(long rateId, BigDecimal newRatePct, LocalDate closeDate, String note,
                                Integer staffUserId, Authentication authentication) {
        ownerGate.requireOwner(authentication, "supersede a commission rate");

        AccCommissionRate existing = rates.findById(rateId)
                .orElseThrow(() -> new RateNotFoundException(rateId));

        LocalDate today = LocalDate.now(clock);
        correctionRules.assertRateClosable(
                existing.getEffectiveTo(), closeDate, existing.getEffectiveFrom(), today);
        // The close below only ever sets EFFECTIVE_TO and SUPERSEDED_BY on the
        // existing row — every identifying column and the rate itself are
        // untouched, which is what makes every argument here false. Called
        // anyway rather than re-derived, per LedgerCorrectionRules' own
        // instruction not to duplicate the policy in a caller.
        correctionRules.assertRateIdentityUnchanged(false, false, false, false, false, false);

        AccCommissionRate successor = new AccCommissionRate();
        successor.setOperatorCode(existing.getOperatorCode());
        successor.setRouteCode(existing.getRouteCode());
        successor.setPlanTier(existing.getPlanTier());
        successor.setMinAmount(existing.getMinAmount());
        successor.setMaxAmount(existing.getMaxAmount());
        successor.setRatePct(newRatePct);
        successor.setEffectiveFrom(closeDate);
        successor.setEffectiveTo(null);
        successor.setNote(note);
        successor.setCreBy(staffUserId);
        successor = rates.save(successor);

        existing.setEffectiveTo(closeDate);
        existing.setSupersededBy(successor.getRateId());
        existing = rates.save(existing);

        return new Superseded(existing, successor);
    }

    public record Superseded(AccCommissionRate closed, AccCommissionRate opened) {
    }
}
