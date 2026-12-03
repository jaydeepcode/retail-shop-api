package com.mangle.retailshopapp.water.service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.mangle.retailshopapp.accounting.LedgerPostingService;
import com.mangle.retailshopapp.accounting.PostedVoucher;
import com.mangle.retailshopapp.accounting.VoucherDraft;
import com.mangle.retailshopapp.accounting.VoucherLeg;
import com.mangle.retailshopapp.accounting.repo.AccVoucherLineRepository;
import com.mangle.retailshopapp.customer.model.CustomerTripLedger;
import com.mangle.retailshopapp.sales.model.RcTxnHeader;
import com.mangle.retailshopapp.water.model.CustomerPayment;

/**
 * Water's two ledger postings — E13/E15 and E14 of design-ledger.md §11.4
 * (`next-session-s7.md` Part 1).
 *
 * <p><b>E12 does not exist as a code path and is not built here.</b> Confirmed
 * with the owner during S7's scoping: cash settlement is always a later,
 * separate {@link WaterTransactionService#persistPayment} call, never part of
 * trip completion itself. Every trip completion is E13 or E15's shape.
 *
 * <p><b>E13 vs E15 is chosen by the sign of the customer's combined
 * {@code AR_WATER}/{@code ADV_WATER} position immediately before this
 * trip</b> — debt or clear posts the whole amount to {@code AR_WATER} (E13);
 * an advance on file posts the whole amount to {@code ADV_WATER} (E15). This
 * is a binary choice, not a split, matching §11.4's table literally (only E14,
 * the receipt, splits a single payment across both accounts). ⚠ One
 * consequence worth naming rather than discovering later: a single trip whose
 * amount exceeds the remaining advance posts its ENTIRE amount to
 * {@code ADV_WATER}, which can carry that account's own standalone balance
 * briefly positive until a later trip or receipt squares it against
 * {@code AR_WATER}. The customer's combined position is always correct; only
 * splitting it per-account within one trip's voucher is deliberately not
 * built — flagged as the still-open owner question in `next-session-s7.md`.
 *
 * <p>A {@code @Component}, not a water-service method, for the same reason
 * {@code TicketLedgerPostings} is one: it is the ledger adapter, holding the
 * leg construction and the idempotency key in one place. Every method is
 * {@code propagation = MANDATORY} — called from inside
 * {@code WaterTransactionService}'s own {@code @Transactional} boundary,
 * never opening one of its own (design-ledger.md §5.1).
 */
@Component
public class WaterLedgerPostings {

    static final String AR_WATER = "AR_WATER";
    static final String ADV_WATER = "ADV_WATER";
    static final String INC_WATER_TRIP = "INC_WATER_TRIP";
    static final String CASH_WATER = "CASH_WATER";
    static final String UPI_CLEARING = "UPI_CLEARING";

    private static final String TYPE_SALES = "SALES";
    private static final String TYPE_RECEIPT = "RECEIPT";
    private static final String SOURCE_WATER_TRIP = "WATER_TRIP";
    private static final String SOURCE_WATER_RECEIPT = "WATER_RECEIPT";

    private final LedgerPostingService ledger;
    private final AccVoucherLineRepository voucherLines;

    public WaterLedgerPostings(LedgerPostingService ledger, AccVoucherLineRepository voucherLines) {
        this.ledger = ledger;
        this.voucherLines = voucherLines;
    }

    /**
     * E13/E15 — posts one completed trip.
     *
     * @param trip        the trip, already saved as {@code COMPLETED} so
     *                    {@code getId()} is set — the idempotency key is its id
     * @param staffUserId who completed it, or {@code null} for an auto-stop
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PostedVoucher postTripCompletion(CustomerTripLedger trip, Integer staffUserId) {
        BigDecimal amount = trip.getCreditAmount();
        BigDecimal netBefore = voucherLines.netPosition(trip.getCustId(), List.of(AR_WATER, ADV_WATER));
        String debitAccount = netBefore.signum() < 0 ? ADV_WATER : AR_WATER;

        List<VoucherLeg> legs = List.of(
                VoucherLeg.debit(debitAccount, amount).withParty(trip.getCustId()),
                VoucherLeg.credit(INC_WATER_TRIP, amount));

        LocalDateTime when = trip.getEndTime();
        VoucherDraft draft = new VoucherDraft(
                TYPE_SALES,
                when.toLocalDate(),
                when,
                "Water trip #" + trip.getId() + ", customer " + trip.getCustId(),
                SOURCE_WATER_TRIP,
                "wt_purchase_details#" + trip.getId(),
                tripKey(trip.getId()),
                null,
                staffUserId,
                legs);

        return ledger.post(draft);
    }

    /**
     * E14 — posts one payment. The split-receipt rule: settle the open
     * {@code AR_WATER} balance first, any remainder becomes an advance on
     * {@code ADV_WATER} — decided by arithmetic, never by asking the operator
     * (design-ledger.md §11.4).
     *
     * @param customerId      who paid
     * @param payment         the amount and method
     * @param paidTransaction the {@code rc_txn_header} row {@code persistPayment}
     *                        already flushed — the idempotency key is its id
     * @param staffUserId     who took the payment, or {@code null}
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PostedVoucher postPayment(Integer customerId, CustomerPayment payment,
            RcTxnHeader paidTransaction, Integer staffUserId) {
        BigDecimal amount = payment.getPaymentAmount();
        BigDecimal owed = owedOnArWater(customerId);
        BigDecimal settled = amount.min(owed);
        BigDecimal remainder = amount.subtract(settled);

        List<VoucherLeg> legs = new ArrayList<>();
        String debitAccount = switch (payment.getPaymentMode()) {
            case CASH -> CASH_WATER;
            case UPI -> UPI_CLEARING;
        };
        legs.add(VoucherLeg.debit(debitAccount, amount)
                .withPaymentMethod(payment.getPaymentMode().name()));

        if (settled.signum() > 0) {
            legs.add(VoucherLeg.credit(AR_WATER, settled).withParty(customerId));
        }
        if (remainder.signum() > 0) {
            legs.add(VoucherLeg.credit(ADV_WATER, remainder).withParty(customerId));
        }

        LocalDateTime when = paidTransaction.getTxnDttm();
        VoucherDraft draft = new VoucherDraft(
                TYPE_RECEIPT,
                when.toLocalDate(),
                when,
                "Water payment, customer " + customerId + ", " + amount,
                SOURCE_WATER_RECEIPT,
                "rc_txn_header#" + paidTransaction.getTxnId(),
                receiptKey(paidTransaction.getTxnId()),
                null,
                staffUserId,
                legs);

        return ledger.post(draft);
    }

    /**
     * This customer's currently open {@code AR_WATER} balance, or zero if
     * clear or in credit. {@code AR_WATER} and {@code ADV_WATER} are never both
     * open at once under {@link #postTripCompletion}'s own routing, so the
     * combined {@code netPosition} query would answer the same question — this
     * reads only {@code AR_WATER} because that is the specific thing a receipt
     * settles first.
     */
    private BigDecimal owedOnArWater(Integer customerId) {
        BigDecimal net = voucherLines.netPosition(customerId, List.of(AR_WATER));
        return net.signum() > 0 ? net : BigDecimal.ZERO;
    }

    /** {@code WATER_TRIP:wt_purchase_details#<id>:COMPLETED}, per design-ledger.md §5.4. */
    static String tripKey(int tripId) {
        return SOURCE_WATER_TRIP + ":wt_purchase_details#" + tripId + ":COMPLETED";
    }

    /** {@code WATER_RECEIPT:rc_txn_header#<id>:SETTLED}, per design-ledger.md §5.4. */
    static String receiptKey(int txnId) {
        return SOURCE_WATER_RECEIPT + ":rc_txn_header#" + txnId + ":SETTLED";
    }
}
