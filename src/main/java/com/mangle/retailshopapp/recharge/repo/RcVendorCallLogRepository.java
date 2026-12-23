package com.mangle.retailshopapp.recharge.repo;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.mangle.retailshopapp.recharge.model.RcVendorCallLog;

@Repository
public interface RcVendorCallLogRepository extends JpaRepository<RcVendorCallLog, Long> {

    /** The drill-down for one recharge, oldest first — every submit/poll/probe attempt. */
    List<RcVendorCallLog> findByRechargeIdOrderByRequestedAtAsc(Integer rechargeId);
}
