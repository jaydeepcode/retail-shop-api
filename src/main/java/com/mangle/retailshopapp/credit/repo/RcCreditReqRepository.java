package com.mangle.retailshopapp.credit.repo;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.mangle.retailshopapp.credit.model.RcCreditReq;
import com.mangle.retailshopapp.credit.model.RcCreditReqDTO;

public interface RcCreditReqRepository extends JpaRepository<RcCreditReq, Integer> {

    @Query("SELECT new com.mangle.retailshopapp.credit.model.RcCreditReqDTO(r.credDttm, "
            + "CASE WHEN r.reqType = 'DBT' THEN r.reqAmt * -1 ELSE 0 END, "
            + "CASE WHEN r.reqType = 'DPAM' THEN r.reqAmt ELSE 0 END, "
            + "SUM(r.reqAmt) OVER (ORDER BY r.credDttm) AS Balance) " + "FROM RcCreditReq r "
            + "WHERE r.custId = :custId " + "ORDER BY r.credDttm DESC")
    List<RcCreditReqDTO> findTransactionHistory(@Param("custId") int custId);

    /**
     * Every customer's net tab, excluding the bank pseudo-customers — the
     * opening-balance call's source for {@code AR_RECHARGE} (negative) and
     * {@code ADV_RECHARGE} (positive), split by sign and never netted
     * (design-ledger-api.md §1.5, log §14.2).
     *
     * <p>A customer who nets to exactly zero is excluded by the {@code HAVING},
     * on purpose: a zero-balance leg would violate {@code ck_line_nonzero} the
     * moment {@link com.mangle.retailshopapp.accounting.OpeningBalanceService}
     * tried to post it.
     *
     * @return rows of {@code [CUST_ID, NET_BALANCE]}; negative means the
     *         customer owes, positive means the shop holds their advance
     */
    @Query("SELECT r.custId, SUM(r.reqAmt) FROM RcCreditReq r "
            + "WHERE r.custId NOT IN :excludedCustIds "
            + "GROUP BY r.custId HAVING SUM(r.reqAmt) <> 0")
    List<Object[]> netBalanceByCustomer(@Param("excludedCustIds") List<Integer> excludedCustIds);
}
