package com.mangle.retailshopapp.recharge.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.mangle.retailshopapp.accounting.LedgerPostingException;
import com.mangle.retailshopapp.accounting.LedgerPostingService;
import com.mangle.retailshopapp.accounting.PostedVoucher;
import com.mangle.retailshopapp.accounting.VoucherDraft;
import com.mangle.retailshopapp.accounting.VoucherLeg;
import com.mangle.retailshopapp.accounting.model.AccVoucher;
import com.mangle.retailshopapp.accounting.model.AccVoucherLine;
import com.mangle.retailshopapp.accounting.model.response.VoucherResponse;
import com.mangle.retailshopapp.accounting.repo.AccVoucherLineRepository;
import com.mangle.retailshopapp.accounting.repo.AccVoucherRepository;
import com.mangle.retailshopapp.credit.model.RcCreditReq;
import com.mangle.retailshopapp.credit.repo.RcCreditReqRepository;
import com.mangle.retailshopapp.recharge.model.request.CreditSettlementRequest;
import com.mangle.retailshopapp.recharge.model.response.CreditSettlementResponse;
import com.mangle.retailshopapp.settlement.SettlementMethod;

/**
 * #16 — {@code POST /recharge/credit/customers/{customerId}/settlements}
 * (next-session-s6.md step 10, design-ledger.md §6.3, implementation-plan.md
 * §0.7). The one endpoint of the credit screen that writes, and ledger-first
 * rather than tally-first — the reason it waited for S6 rather than shipping
 * with #14 and #15.
 *
 * <h2>Allocates over LEDGER LEGS, not the tally</h2>
 *
 * {@code design-api.md} §3.2's original spec allocated a receipt against
 * {@code rc_credit_req}'s single undifferentiated tally. That cannot tell
 * {@code AR_WATER} debt from {@code AR_RECHARGE} debt, and crediting the wrong
 * one would push one business's receivable below what it is actually owed with
 * nothing in the system showing the error (implementation-plan.md §0.7). So
 * this reads {@link AccVoucherLineRepository#openReceivablesOldestFirst}, which
 * is already scoped to {@code REPORT_GROUP = 'RECEIVABLES'} and already
 * oldest-first — each leg names its own account, so the business falls out
 * with <b>no picker and no pro-rata rule</b> (§6.3: "not needed and should not
 * be built").
 *
 * <p>A repayment clears the WHOLE cross-business tab oldest-first (log §14.8):
 * the oldest open {@code AR_*} account is paid in full before the next one is
 * touched, and a surplus beyond every open account credits {@code ADV_RECHARGE},
 * party — never refused, "decided by arithmetic rather than by asking the staff
 * member" (log §2.8).
 *
 * <h2>{@code rc_credit_req} is a byproduct, never the authority</h2>
 *
 * §6.3: from go-live it is written "only as a byproduct of the posting
 * transaction — one row per {@code AR_*} leg, sign and req_type unchanged" —
 * so a payment split across two accounts writes two {@code DPAM} rows, not
 * one, and the {@code ADV_RECHARGE} surplus leg (not an {@code AR_*} leg) is
 * never mirrored. The mirror is skipped entirely on a replay: the rows were
 * already written on the original call, and {@code rc_credit_req} is
 * append-only, so writing them twice would double the tally it still serves
 * (the credit book, #14/#15, until they move to the ledger in phase 2).
 */
@Service
public class CreditSettlementService {

    static final String CASH_RECHARGE = "CASH_RECHARGE";
    static final String UPI_CLEARING = "UPI_CLEARING";
    static final String ADV_RECHARGE = "ADV_RECHARGE";

    private static final String TYPE_RECEIPT = "RECEIPT";
    private static final String SOURCE_CREDIT_RECEIPT = "CREDIT_RECEIPT";
    private static final String REQ_TYPE_PAYMENT = "DPAM";

    private static final BigDecimal ZERO = new BigDecimal("0.00");

    private final LedgerPostingService postings;
    private final AccVoucherRepository vouchers;
    private final AccVoucherLineRepository voucherLines;
    private final RcCreditReqRepository creditRequests;
    private final CustomerDirectoryService customers;
    private final Clock clock;

    public CreditSettlementService(LedgerPostingService postings,
                                   AccVoucherRepository vouchers,
                                   AccVoucherLineRepository voucherLines,
                                   RcCreditReqRepository creditRequests,
                                   CustomerDirectoryService customers,
                                   Clock clock) {
        this.postings = postings;
        this.vouchers = vouchers;
        this.voucherLines = voucherLines;
        this.creditRequests = creditRequests;
        this.customers = customers;
        this.clock = clock;
    }

    /**
     * Records a payment against a customer's tab, or — if {@code idempotencyKey}
     * is already on file — writes nothing and returns the original (409 at the
     * controller).
     *
     * @throws com.mangle.retailshopapp.apierror.CustomerNotFound 404 for an
     *         unknown customer or a ledger account (§2.6) — a ledger account has
     *         no tab to settle
     * @throws LedgerPostingException 422 for a non-positive amount, a
     *         {@code CREDIT} method, or a {@code UPI} line with no reference
     */
    @Transactional
    public CreditSettlementResponse settle(int customerId, CreditSettlementRequest request,
                                           String idempotencyKey, Integer staffUserId) {
        customers.requireCreditable(customerId);

        require(request.method() != SettlementMethod.CREDIT,
                "a settlement cannot be tendered on credit: that would be paying one credit line "
                        + "with another, not clearing the tab.");
        require(request.method() != SettlementMethod.UPI
                        || (request.reference() != null && !request.reference().isBlank()),
                "a UPI settlement needs a reference — UPI_CLEARING is reconciled against the "
                        + "bank statement by it.");

        BigDecimal amount = paise(request.amount());
        require(amount.signum() > 0,
                "a settlement must be positive; " + amount + " was sent.");

        LocalDateTime now = LocalDateTime.now(clock);

        List<VoucherLeg> legs = new ArrayList<>();
        legs.add(switch (request.method()) {
            case CASH -> VoucherLeg.debit(CASH_RECHARGE, amount)
                    .withPaymentMethod(SettlementMethod.CASH.lineType());
            case UPI -> VoucherLeg.debit(UPI_CLEARING, amount)
                    .withPaymentMethod(SettlementMethod.UPI.lineType())
                    .withNarration(request.reference());
            case CREDIT -> throw new IllegalStateException("refused above");
        });

        // Oldest AR_* account first, paid in full before the next is touched
        // (log §14.8). No business picker: each row already names its account.
        BigDecimal remaining = amount;
        for (Object[] row : voucherLines.openReceivablesOldestFirst(customerId)) {
            if (remaining.signum() == 0) {
                break;
            }
            String accountCode = (String) row[0];
            BigDecimal owed = paise((BigDecimal) row[1]);
            BigDecimal applied = remaining.min(owed);
            legs.add(VoucherLeg.credit(accountCode, applied).withParty(customerId));
            remaining = remaining.subtract(applied);
        }

        // Surplus beyond the whole tab: never refused, held as an advance
        // (log §2.8).
        if (remaining.signum() > 0) {
            legs.add(VoucherLeg.credit(ADV_RECHARGE, remaining).withParty(customerId));
        }

        VoucherDraft draft = new VoucherDraft(
                TYPE_RECEIPT, now.toLocalDate(), now,
                narrationFor(request, customerId),
                SOURCE_CREDIT_RECEIPT, "rs_cust_dtls#" + customerId,
                idempotencyKey, null, staffUserId, legs);

        PostedVoucher posted = postings.post(draft);

        List<AccVoucherLine> savedLines = voucherLines.findByVoucherIdOrderByLineNo(posted.voucherId());

        if (!posted.replayed()) {
            mirror(customerId, savedLines, now, staffUserId, request.note());
        }

        AccVoucher voucher = vouchers.findById(posted.voucherId()).orElseThrow(
                () -> new IllegalStateException("voucher " + posted.voucherId() + " vanished after posting"));
        return responseFor(customerId, voucher, savedLines, posted.replayed());
    }

    /**
     * ⚠ A FRESH READ-ONLY TRANSACTION, for the controller's duplicate-key catch
     * — the race between two concurrent first-posts, where the winner's rows are
     * invisible from inside the loser's rolled-back transaction. Same shape as
     * {@code UpiSettlementService.replayed} and {@code OpeningBalanceService.replayed}.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<CreditSettlementResponse> replayed(int customerId, String idempotencyKey) {
        return vouchers.findByIdempotencyKey(idempotencyKey).map(v -> responseFor(
                customerId, v, voucherLines.findByVoucherIdOrderByLineNo(v.getVoucherId()), true));
    }

    /**
     * One {@code DPAM} row per {@code AR_*} credit leg — never for the
     * {@code ADV_RECHARGE} surplus leg, which is not an {@code AR_*} leg (§6.3).
     * {@code rc_credit_req} has no business column, so a payment split across
     * two accounts is exactly two rows here, each carrying only its own share.
     */
    private void mirror(int customerId, List<AccVoucherLine> lines, LocalDateTime when,
                        Integer staffUserId, String note) {
        for (AccVoucherLine line : lines) {
            if (ADV_RECHARGE.equals(line.getAccountCode()) || line.getCrAmount().signum() <= 0) {
                continue;
            }
            RcCreditReq row = new RcCreditReq();
            row.setCustId(customerId);
            row.setCredDttm(when);
            row.setReqType(REQ_TYPE_PAYMENT);
            row.setReqAmt(line.getCrAmount());
            row.setCreBy(staffUserId);
            row.setNote(note);
            creditRequests.save(row);
        }
    }

    private CreditSettlementResponse responseFor(int customerId, AccVoucher voucher,
                                                  List<AccVoucherLine> lines, boolean replayed) {
        VoucherResponse voucherResponse = VoucherResponse.from(voucher, lines, replayed);
        return CreditSettlementResponse.from(customerId, voucherResponse, replayed);
    }

    private static String narrationFor(CreditSettlementRequest request, int customerId) {
        String base = "Credit settlement, customer " + customerId + ", " + request.amount();
        return request.note() == null || request.note().isBlank() ? base : base + " — " + request.note();
    }

    private static BigDecimal paise(BigDecimal amount) {
        return amount == null ? ZERO : amount.setScale(2, RoundingMode.UNNECESSARY);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new LedgerPostingException(message);
        }
    }
}
