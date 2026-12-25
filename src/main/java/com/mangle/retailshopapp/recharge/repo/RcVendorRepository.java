package com.mangle.retailshopapp.recharge.repo;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.mangle.retailshopapp.recharge.model.RcVendor;

@Repository
public interface RcVendorRepository extends JpaRepository<RcVendor, String> {

    /**
     * The vendor serving a route, if any and if it still offers polling.
     *
     * <p>At most one vendor per route today (§3's design has no provision for
     * two vendors sharing a route in v1), so the first active, poll-capable
     * match is the only one there is.
     */
    Optional<RcVendor> findByRouteCodeAndActiveTrueAndSupportsPollTrue(String routeCode);

    /**
     * Every vendor the balance health probe (§5.3, §7 step 6) should check —
     * vendor-agnostic on purpose, same reasoning as
     * {@code RechargeGatewayPollJob}: this covers every active vendor, not
     * just A1Topup, with no change needed when a second one arrives.
     */
    List<RcVendor> findByActiveTrue();
}
