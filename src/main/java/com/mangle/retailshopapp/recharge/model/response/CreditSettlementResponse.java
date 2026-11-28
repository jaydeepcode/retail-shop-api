package com.mangle.retailshopapp.recharge.model.response;

import java.math.BigDecimal;
import java.util.List;

import com.mangle.retailshopapp.accounting.model.response.VoucherResponse;

/**
 * The result of #16, {@code POST /recharge/credit/customers/{customerId}/settlements}
 * (next-session-s6.md step 10).
 *
 * <p>⚠ {@code allocations} IS DERIVED FROM THE VOUCHER'S OWN LEGS, not from
 * whatever the service computed before posting — the same lesson
 * {@code VoucherResponse}'s own class comment records: a replay must answer
 * with what is actually on file, and the only legs on file after a replay are
 * the ORIGINAL ones. {@link #from} reads every credit leg off {@code voucher},
 * so a fresh post and a replay build this record the identical way.
 *
 * <p>No business picker and no per-business split to report (log §14.8,
 * design-ledger.md §6.3): {@code allocations} simply lists whichever
 * {@code AR_*}/{@code ADV_RECHARGE} accounts the voucher actually credited, in
 * the order the oldest-first allocation put them on the voucher.
 */
public record CreditSettlementResponse(
        int customerId,
        BigDecimal amountReceived,
        List<Allocation> allocations,
        VoucherResponse voucher,
        boolean replayed) {

    /** One credited leg: an {@code AR_*} account paid down, or the
     * {@code ADV_RECHARGE} surplus beyond the whole tab. */
    public record Allocation(String accountCode, BigDecimal amount) {
    }

    public static CreditSettlementResponse from(int customerId, VoucherResponse voucher,
                                                boolean replayed) {
        BigDecimal amountReceived = voucher.legs().stream()
                .filter(leg -> leg.dr().signum() > 0)
                .map(VoucherResponse.Leg::dr)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        List<Allocation> allocations = voucher.legs().stream()
                .filter(leg -> leg.cr().signum() > 0)
                .map(leg -> new Allocation(leg.accountCode(), leg.cr()))
                .toList();

        return new CreditSettlementResponse(customerId, amountReceived, allocations, voucher, replayed);
    }
}
