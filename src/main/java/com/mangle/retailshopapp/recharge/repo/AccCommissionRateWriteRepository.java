package com.mangle.retailshopapp.recharge.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.mangle.retailshopapp.recharge.model.AccCommissionRate;

/**
 * The write side of {@code acc_commission_rate}, for the rate-admin screen
 * (next-session-rates-screen.md, backend scope 1).
 *
 * <p>{@code AccCommissionRateRepository} stays a bare {@code Repository} on
 * purpose — its own javadoc says an unused {@code save} there "would be a way
 * around" §4.1's "closed and superseded, never edited". This is the narrow new
 * surface instead: a full {@code JpaRepository} so {@code CommissionRateAdminService}
 * can both update the row being closed (only {@code EFFECTIVE_TO} and
 * {@code SUPERSEDED_BY} change) and insert its successor in the same
 * transaction, with {@code findById} for the close-by-id lookup.
 */
@Repository
public interface AccCommissionRateWriteRepository extends JpaRepository<AccCommissionRate, Long> {
}
