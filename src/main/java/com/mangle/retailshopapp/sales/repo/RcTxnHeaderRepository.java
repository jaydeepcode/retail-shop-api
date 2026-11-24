package com.mangle.retailshopapp.sales.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.mangle.retailshopapp.sales.model.RcTxnHeader;

@Repository
public interface RcTxnHeaderRepository extends JpaRepository<RcTxnHeader, Integer> {
}

