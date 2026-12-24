package com.mangle.retailshopapp.recharge.repo;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.mangle.retailshopapp.recharge.model.RcVendorOperatorMap;

@Repository
public interface RcVendorOperatorMapRepository extends JpaRepository<RcVendorOperatorMap, Integer> {

    Optional<RcVendorOperatorMap> findByVendorCodeAndOperatorCode(String vendorCode, String operatorCode);
}
