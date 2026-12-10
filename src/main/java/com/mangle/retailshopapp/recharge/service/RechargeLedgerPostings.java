package com.mangle.retailshopapp.recharge.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.PageRequest;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.mangle.retailshopapp.accounting.LedgerPostingException;
import com.mangle.retailshopapp.accounting.LedgerPostingService;
import com.mangle.retailshopapp.accounting.PostedVoucher;
import com.mangle.retailshopapp.accounting.VoucherDraft;
import com.mangle.retailshopapp.accounting.VoucherLeg;
import com.mangle.retailshopapp.accounting.model.AccAccount;
import com.mangle.retailshopapp.accounting.model.AccFloatMovement;
import com.mangle.retailshopapp.accounting.model.AccVoucher;
import com.mangle.retailshopapp.accounting.model.AccVoucherLine;
import com.mangle.retailshopapp.accounting.repo.AccAccountRepository;
import com.mangle.retailshopapp.accounting.repo.AccFloatMovementRepository;
import com.mangle.retailshopapp.accounting.repo.AccFloatMovementRepository.SaleUnderRate;
import com.mangle.retailshopapp.accounting.repo.AccVoucherLineRepository;
import com.mangle.retailshopapp.accounting.repo.AccVoucherRepository;
import com.mangle.retailshopapp.apierror.FloatAccountNotDerivableException;
import com.mangle.retailshopapp.apierror.NoCommissionRateException;
import com.mangle.retailshopapp.apierror.RateNotFoundException;
import com.mangle.retailshopapp.recharge.domain.FloatConsumption;
import com.mangle.retailshopapp.recharge.domain.ResidualMode;
import com.mangle.retailshopapp.recharge.domain.SettlementPlan;
import com.mangle.retailshopapp.recharge.model.AccCommissionRate;
import com.mangle.retailshopapp.recharge.model.RcOperator;
import com.mangle.retailshopapp.recharge.model.RcRecharge;
import com.mangle.retailshopapp.recharge.model.RefRechargeRoute;
import com.mangle.retailshopapp.recharge.repo.AccCommissionRateRepository;
import com.mangle.retailshopapp.recharge.repo.AccCommissionRateWriteRepository;
import com.mangle.retailshopapp.recharge.repo.RefRechargeRouteRepository;
import com.mangle.retailshopapp.settlement.SettlementLine;
import com.mangle.retailshopapp.settlement.SettlementMethod;

/**
 * The two-stage recharge posting (log §7.2, design-ledger.md §11.1).
 *
 * <p>⚠ TWO VOUCHERS PER SALE, AND THE SPLIT IS THE DECISION. §7.2 overturned
 * design-ledger.md:1215-1221, which posted the whole Sales voucher when the
 * payment settled:
 *
 * <table border="1">
 *   <caption>The life of one sale</caption>
 *   <tr><th>When</th><th>Voucher</th></tr>
 *   <tr><td>payment settled</td>
 *       <td>{@code Dr CASH_RECHARGE} (or {@code UPI_CLEARING}, or
 *           {@code AR_RECHARGE} on credit) / {@code Cr RCHG_PENDING}</td></tr>
 *   <tr><td>recharge completed</td>
 *       <td>{@code Dr RCHG_PENDING} / {@code Cr FLOAT_<wallet>} +
 *           {@code Cr INC_RCHG_COMM} (+ {@code Cr INC_RCHG_SURCHARGE})</td></tr>
 * </table>
 *
 * <p>Why not one voucher at either end. Posting everything at COMPLETED means
 * that between the operator taking cash and marking the recharge done,
 * physically-collected cash exists in the drawer and nowhere in the ledger —
 * across midnight that makes day 1's count over, and a recharge that fails and is
 * not refunded leaves cash in the drawer with no ledger entry at all. Posting
 * everything at SETTLED means every {@code FAILED} recharge needs a reversing
 * entry, which is the exact argument §2.7 used to reject recognising water
 * revenue at trip creation.
 *
 * <p>The two-stage form makes the FAILURE PATH FREE — "the single biggest
 * saving: the failure path is the common one". Nothing posts on failure; the
 * money simply stays in {@code RCHG_PENDING}, which is also what makes open
 * exposure a readable account balance rather than a query over status joins.
 *
 * <p><b>A {@code @Component}, not a ninth service.</b> §5.1 names eight services
 * and this is not one of them — it is the ledger adapter they share, holding the
 * leg construction, the rate lookup, the float derivation and the idempotency
 * keys in one place so that the settle and complete paths cannot drift on any of
 * them. Putting it in either service would duplicate it in the other.
 *
 * <p>Every method here is {@code propagation = MANDATORY}, matching
 * {@code LedgerPostingService}. §5.1 calls that "the single most valuable line in
 * this design": a future caller that forgets {@code @Transactional} throws on its
 * first call rather than silently committing the ledger write separately from the
 * operational one.
 */
@Component
public class RechargeLedgerPostings {

    static final String CASH_RECHARGE = "CASH_RECHARGE";
    static final String UPI_CLEARING = "UPI_CLEARING";
    static final String AR_RECHARGE = "AR_RECHARGE";
    static final String RCHG_PENDING = "RCHG_PENDING";
    static final String INC_RCHG_COMM = "INC_RCHG_COMM";
    static final String INC_RCHG_SURCHARGE = "INC_RCHG_SURCHARGE";

    private static final String SOURCE_RECHARGE_SALE = "RECHARGE_SALE";
    private static final String TYPE_SALES = "SALES";
    private static final String TYPE_JOURNAL = "JOURNAL";
    private static final String TYPE_PAYMENT = "PAYMENT";
    private static final String TYPE_RECEIPT = "RECEIPT";
    private static final String SOURCE_CORRECTION = "CORRECTION";
    private static final String SOURCE_REFUND = "REFUND";

    /** {@code ref_float_movement_type}: 'Float consumed by a recharge' (V21:199). */
    private static final String MOVEMENT_SALE = "SALE";

    /** {@code ref_float_movement_type}: 'Float returned by a failed or voided recharge' (V21:200). */
    private static final String MOVEMENT_REVERSAL = "REVERSAL";

    /** {@code ref_float_pattern}: bonus face value on top-up (FRD §7.2.1, V21:193). */
    private static final String BONUS_TOPUP = "BONUS_TOPUP";

    /**
     * {@code WA = 1.0} for a {@code TXN_RATE} wallet (A1Topup, the only one left).
     *
     * <p>Pay ₹X receive ₹X, so cost equals face and the ratio is exactly 1.0 —
     * reading it from {@code acc_float_movement} would return the same number,
     * so the constant is simpler for the one wallet where the ratio can never
     * move. {@code FLOAT_ARTL}/{@code FLOAT_VI}/{@code FLOAT_RJIO} are
     * {@code BONUS_TOPUP} as of V37 (log §18/§19) and read the live ratio instead
     * — see {@link #consumptionFor}.
     */
    private static final BigDecimal WA_AT_PARITY = BigDecimal.ONE.setScale(8);

    private final LedgerPostingService ledger;
    private final AccCommissionRateRepository rates;
    private final AccCommissionRateWriteRepository ratesById;
    private final RefRechargeRouteRepository routes;
    private final AccAccountRepository accounts;
    private final AccFloatMovementRepository floatMovements;
    private final AccVoucherRepository vouchers;
    private final AccVoucherLineRepository lines;
    private final OwnerOnlyGate ownerGate;

    public RechargeLedgerPostings(LedgerPostingService ledger,
                                  AccCommissionRateRepository rates,
                                  AccCommissionRateWriteRepository ratesById,
                                  RefRechargeRouteRepository routes,
                                  AccAccountRepository accounts,
                                  AccFloatMovementRepository floatMovements,
                                  AccVoucherRepository vouchers,
                                  AccVoucherLineRepository lines,
                                  OwnerOnlyGate ownerGate) {
        this.ledger = ledger;
        this.rates = rates;
        this.ratesById = ratesById;
        this.routes = routes;
        this.accounts = accounts;
        this.floatMovements = floatMovements;
        this.vouchers = vouchers;
        this.lines = lines;
        this.ownerGate = ownerGate;
    }

    /**
     * Stage one: the cash is in, the recharge has not happened yet.
     *
     * <p>One debit leg per settlement line, because the three tenders land in
     * three different accounts and the day's reconciliation needs them apart:
     * cash in the drawer, UPI awaiting next-morning settlement, and a receivable
     * on a named customer. One credit leg for the whole basket, because
     * {@code RCHG_PENDING} is what the recharges will be drawn from.
     *
     * <p>The credit leg carries {@code partyCustId}: {@code AR_RECHARGE} has
     * {@code REQUIRES_PARTY = TRUE}, and {@code LedgerPostingService} refuses a
     * leg without it — "a receivable with no party cannot appear on anyone's
     * statement".
     *
     * @param paymentId the {@code rc_txn_header} id; the idempotency key's subject
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PostedVoucher postSettlement(int paymentId, SettlementPlan plan, Integer staffUserId,
                                        LocalDateTime when) {
        List<VoucherLeg> legs = new ArrayList<>();

        for (SettlementLine line : plan.settlementLines()) {
            // ⚠ lineType(), NOT name(). acc_voucher_line.PAYMENT_METHOD
            // foreign-keys ref_payment_line_type, whose three codes are CASH, UPI
            // and CRDT — the wire name is CREDIT and the column value is CRDT
            // (V9's seeds, and 2,844 historical rows). Using the enum's name here
            // fails fk_line_paymeth on every credit sale, which is a failure that
            // only appears when a basket actually carries credit.
            legs.add(switch (line.method()) {
                case CASH -> VoucherLeg.debit(CASH_RECHARGE, line.amount())
                        .withPaymentMethod(line.method().lineType());
                case UPI -> VoucherLeg.debit(UPI_CLEARING, line.amount())
                        .withPaymentMethod(line.method().lineType())
                        .withNarration(line.reference());
                case CREDIT -> VoucherLeg.debit(AR_RECHARGE, line.amount())
                        .withParty(line.customerId())
                        .withPaymentMethod(line.method().lineType())
                        .withNarration(line.note());
            });
        }

        legs.add(VoucherLeg.credit(RCHG_PENDING, plan.totalDue()));

        VoucherDraft draft = new VoucherDraft(
                TYPE_SALES,
                when.toLocalDate(),
                when,
                "Recharge sale settled, payment P-" + paymentId,
                SOURCE_RECHARGE_SALE,
                "rc_txn_header#" + paymentId,
                settlementKey(paymentId),
                null,
                staffUserId,
                legs);

        return ledger.post(draft);
    }

    /**
     * Stage two: the recharge happened, so the float is consumed and the income
     * is earned.
     *
     * <p>⚠ KEYED ON THE RECHARGE, NOT THE HEADER (log §7.2). That is what makes a
     * retry's completion a distinct post with no special-casing: the retry is a
     * new {@code rc_recharge} row under the SAME payment, so a header-keyed
     * idempotency key would collide with the original's completion.
     *
     * @throws NoCommissionRateException 422 — the income post is refused and the
     *         amount stays in {@code RCHG_PENDING}. Safe precisely because stage
     *         one already happened: the sale stands, the customer is not kept
     *         waiting, and a genuine miss means a config hole that should be loud
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PostedVoucher postCompletion(RcRecharge recharge, RcOperator operator,
                                        RefRechargeRoute route, Integer staffUserId,
                                        LocalDateTime when) {
        // ⚠ THE FLOAT ACCOUNT IS CHECKED BEFORE THE RATE, and the order is a
        // decision rather than an accident. Both can be wrong at once — BSNL on
        // DIRECT has neither a wallet nor a rate — and the rate message would win
        // if the lookup ran first, telling the user to add a commission rate for
        // a route the operator has no connection on. §2.4:86 gives BSNL no direct
        // connection at all, so no rate should ever be added there.
        //
        // The float derivation landing on nothing means THE ROUTE IS IMPOSSIBLE
        // for this operator, which is the more fundamental fault and the one
        // whose message can actually be acted on. Checking it first keeps §8.2's
        // rate refusal for what §8.2 is about: a config hole on a route that IS
        // reachable.
        String floatAccount = route.floatAccountFor(recharge.getOperatorCode());

        // Two distinct ways this fails, and both are now a 422 the counter can
        // act on rather than a 500 with the explanation buried in a log. A null
        // means the route has no derivation at all (SARAVATE); a missing account
        // means the derivation named a wallet nobody holds, which is what a
        // DIRECT pairing does for BSNL or any TV operator.
        List<AccAccount> wallets = floatAccount == null
                ? List.of() : accounts.findByAccountCodeIn(List.of(floatAccount));
        if (wallets.isEmpty()) {
            throw new FloatAccountNotDerivableException(
                    recharge.getOperatorCode(), route.getCode(), floatAccount);
        }

        ConsumptionAndRate consumed = computeConsumption(recharge, operator, route, wallets.get(0));
        FloatConsumption consumption = consumed.consumption();

        List<VoucherLeg> legs = new ArrayList<>();

        // Dr the whole amount the customer paid for this line, surcharge
        // included: that is what stage one put into RCHG_PENDING for it.
        legs.add(VoucherLeg.debit(RCHG_PENDING, recharge.lineTotal()));

        // Cr the float by the COST consumed, not the face the portal will debit
        // (design-ledger.md §3.1: the GL carries cost basis, face value lives
        // only in acc_float_movement/acc_float_batch). For a TXN_RATE wallet
        // WA = 1 so costConsumed == faceConsumed and this was indistinguishable
        // from crediting face; for a BONUS_TOPUP wallet the two diverge and
        // crediting faceConsumed here would overstate the float leg by the
        // unrecognised commission, breaking voucher balance (collected =
        // costConsumed + commission, never faceConsumed + commission).
        legs.add(VoucherLeg.credit(floatAccount, consumption.costConsumed()));

        // Cr commission BY SUBTRACTION. Computing A x r separately is what puts a
        // plug figure in the voucher and stops it balancing to the paisa.
        //
        // ⚠ GUARDED, AND WITHOUT THE GUARD ONE LIVE OPERATOR COULD NOT BE SOLD AT
        // ALL. LedgerPostingService refuses a zero leg ("a leg cannot be zero"),
        // and a zero commission is not an edge case here: V25 seeds BIGTV at
        // RATE_PCT 0.000000 and V28 repoints its default route to A1TOPUP, which
        // is where that rate lives — so BIGTV is fully sellable, and every
        // completion threw LedgerPostingException, rolled the transaction back,
        // left the status at AWAITING_RECHARGE and returned a 500. The cash was
        // already collected and stuck in RCHG_PENDING with no exit.
        //
        // A zero rate MUST post rather than refuse. §8.4 is explicit: seed "at
        // zero rather than at a guess ... so the operator can trade from day
        // one", and "the tail can carry provisional zeros and be corrected by
        // journal". That is a different case from §8.2's MISSING rate, which does
        // refuse — a stated zero is a known placeholder, an absent row is a
        // config hole. At r = 0 the portal debits the full face value, so the
        // float leg carries the whole amount and no income is recognised, which
        // is exactly what "we do not know this rate yet" means.
        //
        // Found by code review, confirmed by execution. The arithmetic was
        // tested (FloatConsumptionTest.zeroRateAtParity asserts commission is
        // 0.00) and a voucher was never posted with it — the same gap between two
        // correct tests that hid the drawer identity.
        if (consumption.commission().signum() > 0) {
            legs.add(VoucherLeg.credit(INC_RCHG_COMM, consumption.commission()));
        }

        // Cr the shop's own charge as its OWN leg, computed directly rather than
        // by subtraction (log §15.11). Keeping it out of INC_RCHG_COMM is an
        // invariant rather than reporting taste: operator commission stays
        // exactly A - round(A x (1 - r), 2), so it remains checkable against the
        // rate card and the portal debit. Fold the surcharge in and no query can
        // say whether a discrepancy is a wrong rate or a surcharge.
        if (recharge.getSurcharge().signum() > 0) {
            legs.add(VoucherLeg.credit(INC_RCHG_SURCHARGE, recharge.getSurcharge()));
        }

        VoucherDraft draft = new VoucherDraft(
                TYPE_SALES,
                when.toLocalDate(),
                when,
                "Recharge completed, R-" + recharge.getRechargeId(),
                SOURCE_RECHARGE_SALE,
                "rc_recharge#" + recharge.getRechargeId(),
                completionKey(recharge.getRechargeId()),
                null,
                staffUserId,
                legs);

        PostedVoucher posted = ledger.post(draft);

        // ⚠ GUARDED ON replayed(). A completion retried under the same
        // idempotency key must write nothing a second time — ledger.post already
        // refuses to re-insert the voucher, but acc_float_movement has no unique
        // constraint of its own to catch a second SALE row the way uk_fbatch_voucher
        // catches a second TOPUP batch (ManualVoucherService's own comment on why
        // that check has to be explicit here too).
        if (!posted.replayed()) {
            AccFloatMovement movement = new AccFloatMovement();
            movement.setAccountCode(floatAccount);
            movement.setMovementType(MOVEMENT_SALE);
            // Signed, and negative on a sale: face and cost both fall.
            movement.setFaceDelta(consumption.faceConsumed().negate());
            movement.setCostDelta(consumption.costConsumed().negate());
            movement.setBatchId(null);
            movement.setVoucherId(posted.voucherId());
            movement.setRechargeId(recharge.getRechargeId());
            movement.setAppliedWa(consumption.weightedAverageCost());
            movement.setAppliedRateId(consumed.appliedRateId());
            movement.setMovedAt(when);
            floatMovements.saveAndFlush(movement);
        }

        return posted;
    }

    /**
     * Reverses a recharge's COMPLETION voucher, returning the money to
     * {@code RCHG_PENDING}.
     *
     * <p>⚠ WITHOUT THIS, TWO LEGAL TRANSITIONS LEFT THE LEDGER OVERSTATING
     * INCOME. {@code RechargeStatus} deliberately allows
     * {@code COMPLETED → FAILED} (the operator never delivered) and
     * {@code COMPLETED → VOIDED} (the sale should not exist), both added by log
     * §7.1. On either path stage two has already run, so {@code INC_RCHG_COMM},
     * {@code INC_RCHG_SURCHARGE} and the float consumption stayed recognised for
     * a recharge that did not happen — while the day summary dropped the sale
     * from takings and reported {@code heldPending} as zero, because
     * {@code RCHG_PENDING} had already been cleared. Cash in the drawer
     * reconciled to nothing.
     *
     * <p><b>A dated reversing JOURNAL, never an edit or a delete.</b> FRD §8.3
     * mandates exactly this form after an account's reconciliation point, and it
     * is correct before that point too — merely less tidy than the
     * delete-and-repost §8.3 permits there. Choosing between the two is what
     * {@code LedgerCorrectionRules} is for, and S2 shipped it with no caller; a
     * journal is the form that is right in BOTH cases, so this does not need that
     * decision in order to stop being wrong. The original voucher is left
     * untouched, which V23's trigger would enforce anyway.
     *
     * <p><b>⚠ THE CASH LEG IS NEVER TOUCHED.</b> design-api.md §3.2: "a void
     * never touches money the shop still holds." The customer genuinely paid and
     * the cash is genuinely in the drawer, so only the completion is reversed and
     * the amount returns to {@code RCHG_PENDING} — from where §7.4's residual
     * mechanism settles it, by handing the cash back, refunding by UPI, or
     * reducing a named customer's tab.
     *
     * <p>Idempotent on its own key, so reversing twice writes nothing. Returns
     * {@code null} when there is no completion voucher to reverse, which is the
     * ordinary {@code AWAITING_RECHARGE → FAILED} path — the common case, and the
     * one log §7.2 made free.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PostedVoucher reverseCompletion(RcRecharge recharge, Integer staffUserId,
                                           String reason, LocalDateTime when) {
        var original = vouchers.findByIdempotencyKey(completionKey(recharge.getRechargeId()));
        if (original.isEmpty()) {
            // Never completed, so there is nothing recognised to take back.
            return null;
        }
        AccVoucher completion = original.get();

        List<VoucherLeg> mirrored = new ArrayList<>();
        for (AccVoucherLine line : lines.findByVoucherIdOrderByLineNo(completion.getVoucherId())) {
            // Each leg flipped: what was debited is credited back, and the other
            // way round. Mirroring rather than recomputing matters — recomputing
            // would use today's rate and today's surcharge, and so would reverse
            // a different amount from the one that was posted.
            VoucherLeg leg = line.getDrAmount().signum() > 0
                    ? VoucherLeg.credit(line.getAccountCode(), line.getDrAmount())
                    : VoucherLeg.debit(line.getAccountCode(), line.getCrAmount());
            if (line.getPartyCustId() != null) {
                leg = leg.withParty(line.getPartyCustId());
            }
            if (line.getPaymentMethod() != null) {
                leg = leg.withPaymentMethod(line.getPaymentMethod());
            }
            mirrored.add(leg.withNarration("reversal of voucher " + completion.getVoucherId()));
        }

        VoucherDraft draft = new VoucherDraft(
                TYPE_JOURNAL,
                // Dated TODAY, not the day the completion was posted. FRD §8.3:
                // "a JOURNAL dated the day the mistake was found". Back-dating it
                // would silently restate a day that may already be reconciled.
                when.toLocalDate(),
                when,
                "Reversal of R-%d completion: %s".formatted(
                        recharge.getRechargeId(),
                        reason == null || reason.isBlank() ? "no reason given" : reason),
                SOURCE_CORRECTION,
                "rc_recharge#" + recharge.getRechargeId(),
                reversalKey(recharge.getRechargeId()),
                completion.getVoucherId(),
                staffUserId,
                mirrored);

        PostedVoucher posted = ledger.post(draft);

        // Mirror the SALE movement the same way the GL legs above are mirrored
        // — not recomputed, so a WA that has moved on since does not change what
        // this reversal gives back. Empty when the completion predates this
        // write existing at all (a historical recharge, from before V37): there
        // is nothing recorded to take back, which is not an error.
        if (!posted.replayed()) {
            floatMovements.findByRechargeIdAndMovementType(recharge.getRechargeId(), MOVEMENT_SALE)
                    .ifPresent(sale -> {
                        AccFloatMovement reversal = new AccFloatMovement();
                        reversal.setAccountCode(sale.getAccountCode());
                        reversal.setMovementType(MOVEMENT_REVERSAL);
                        reversal.setFaceDelta(sale.getFaceDelta().negate());
                        reversal.setCostDelta(sale.getCostDelta().negate());
                        reversal.setBatchId(null);
                        reversal.setVoucherId(posted.voucherId());
                        reversal.setRechargeId(recharge.getRechargeId());
                        reversal.setAppliedWa(sale.getAppliedWa());
                        reversal.setAppliedRateId(sale.getAppliedRateId());
                        reversal.setMovedAt(when);
                        reversal.setNote("Reversal of movement " + sale.getMovementId());
                        floatMovements.saveAndFlush(reversal);
                    });
        }

        return posted;
    }

    /**
     * Money stops being held: the residual of a lower retry, or a refund
     * (log §7.4, §7.3).
     *
     * <p><b>⚠ NOTHING IS REVERSED HERE, and working out why is the whole
     * saving.</b> Under §7.2 a failed recharge never consumed float and never
     * recognised income — "FAILED needs no reversing entry at all. The money
     * simply stays in {@code RCHG_PENDING}." So this is not a correction of an
     * earlier posting; it is the second half of a sale that was always going to
     * have one. §7.3 states the refund voucher in exactly this form and calls it
     * "now trivial".
     *
     * <p>The three paths that reach this method, and what each has already done:
     *
     * <ol>
     *   <li><b>retry at a lower amount</b> — nothing posted at retry time; this
     *       settles what the retry will not consume;
     *   <li><b>refund after {@code AWAITING_RECHARGE → FAILED}</b> — nothing was
     *       ever posted beyond stage one;
     *   <li><b>refund after {@code COMPLETED → FAILED}</b> — the completion was
     *       already reversed by {@link #reverseCompletion} when the status moved,
     *       so the money is back in {@code RCHG_PENDING} and this is again the
     *       only posting left. §7.4: "Decisions 1 and 4 converge on one screen and
     *       one posting rule."
     * </ol>
     *
     * <p>⚠ THERE WAS A FOURTH — a {@code VOIDED} sale's residual, which behaved as
     * (3) does. The void path was removed on 2026-10-21, and the shape of (3) is
     * exactly why: a void left the money here and nothing could take it out again,
     * because {@code RechargeFailureResolutionService} accepts no status but
     * {@code FAILED}.
     *
     * <p>None of the three needs a reversal written here, and a second one in
     * case (3) would take the income back twice.
     *
     * <p>The credit side is fixed by the mode and never by the caller's opinion
     * (§7.4's table). A {@code PAYMENT} voucher rather than a {@code JOURNAL}:
     * money genuinely leaves, which is what {@code ref_voucher_type}'s "Money
     * paid out" is, and a journal would file an ordinary refund as a correction.
     *
     * @param customerId required by {@code CREDIT_REDUCTION}, whose account
     *                   carries {@code REQUIRES_PARTY = TRUE}
     * @param reference the UPI transaction reference, required by {@code UPI} and
     *                  unused by the other modes. It lands on the
     *                  {@code UPI_CLEARING} leg, which is where reconciliation
     *                  against the bank reads it
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PostedVoucher postResidual(int failedRechargeId, BigDecimal amount, ResidualMode mode,
                                      Integer customerId, Integer staffUserId, String narration,
                                      String reference, LocalDateTime when) {
        VoucherLeg credit = switch (mode) {
            case CASH -> VoucherLeg.credit(CASH_RECHARGE, amount)
                    .withPaymentMethod(SettlementMethod.CASH.lineType());
            // The exact mirror of postSettlement's UPI tender leg, lineType() and
            // all: the sale debited UPI_CLEARING and this credits it, so both
            // legs return to zero. The narration carries the UPI transaction
            // reference, which ResidualMode.needsReference() makes mandatory —
            // UPI_CLEARING is IS_RECONCILABLE, so this amount surfaces when UPI
            // is reconciled against the bank and the reference is what makes it
            // identifiable there.
            case UPI -> VoucherLeg.credit(UPI_CLEARING, amount)
                    .withPaymentMethod(SettlementMethod.UPI.lineType())
                    .withNarration(reference);
            case CREDIT_REDUCTION -> VoucherLeg.credit(AR_RECHARGE, amount).withParty(customerId);
        };

        VoucherDraft draft = new VoucherDraft(
                TYPE_PAYMENT,
                when.toLocalDate(),
                when,
                narration,
                SOURCE_REFUND,
                "rc_recharge#" + failedRechargeId,
                residualKey(failedRechargeId),
                null,
                staffUserId,
                List.of(VoucherLeg.debit(RCHG_PENDING, amount), credit));

        return ledger.post(draft);
    }

    /**
     * More money comes in, because the retry costs more than was collected
     * (log §7.4's "opposite direction").
     *
     * <p>§7.4 describes this as the retry's completion debiting
     * {@code RCHG_PENDING 600} "plus the extra ₹50 from {@code CASH_RECHARGE}
     * (collected now) or {@code AR_RECHARGE} (owed)" — one voucher drawing on two
     * sources. <b>It is posted here as the mirror of the residual instead</b>:
     * the extra is taken into {@code RCHG_PENDING} now, and the retry's
     * completion then draws its whole line total from that one account like any
     * other recharge. The two forms put identical net amounts in identical
     * accounts; this one leaves {@link #postCompletion} untouched, which is what
     * §7.2 means by "keying the second on the recharge row … makes a retry's
     * completion a distinct post with no special-casing".
     *
     * <p>A {@code RECEIPT} voucher, and the method is one of the three the settle
     * path already supports rather than the two §7.4 names — the tender line and
     * the debit leg are the same machinery as {@link #postSettlement}, so a
     * customer topping up by UPI costs nothing extra to accept.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PostedVoucher postTopUp(int failedRechargeId, BigDecimal amount,
                                   SettlementMethod method, Integer customerId,
                                   Integer staffUserId, String narration, LocalDateTime when) {
        VoucherLeg debit = switch (method) {
            case CASH -> VoucherLeg.debit(CASH_RECHARGE, amount)
                    .withPaymentMethod(method.lineType());
            case UPI -> VoucherLeg.debit(UPI_CLEARING, amount)
                    .withPaymentMethod(method.lineType());
            case CREDIT -> VoucherLeg.debit(AR_RECHARGE, amount)
                    .withParty(customerId)
                    .withPaymentMethod(method.lineType());
        };

        VoucherDraft draft = new VoucherDraft(
                TYPE_RECEIPT,
                when.toLocalDate(),
                when,
                narration,
                SOURCE_RECHARGE_SALE,
                "rc_recharge#" + failedRechargeId,
                topUpKey(failedRechargeId),
                null,
                staffUserId,
                List.of(debit, VoucherLeg.credit(RCHG_PENDING, amount)));

        return ledger.post(draft);
    }

    /**
     * Posts the aggregate correction for a provisional rate, now closed and
     * superseded, that turned out wrong (next-session-rates-screen.md, backend
     * scope 3; recharge-technical-decisions.md §8.4, design-ledger.md:941).
     *
     * <p><b>The owner-only check is the first thing this method does</b>, same
     * as {@code CommissionRateAdminService.supersede}.
     *
     * <p>{@code oldRateId} is the CLOSED row — the one whose {@code RATE_PCT}
     * turned out provisional or wrong — not its successor. It must already have
     * been superseded (scope 2): the true rate to correct TOWARD is read off
     * {@code SUPERSEDED_BY}, never from a value this request carries, so the
     * correction can never name a figure the rate table itself does not also
     * say is now current.
     *
     * <p>⚠ ONLY REACHES A {@code TXN_RATE} WALLET. For a {@code BONUS_TOPUP}
     * wallet ({@code FLOAT_ARTL}/{@code FLOAT_RJIO}/{@code FLOAT_VI}, V37) the
     * rate is never applied at sale time — {@link #computeConsumption} forces
     * {@code r = 0} and leaves {@code APPLIED_RATE_ID} null — so there is no GL
     * posting here to have gotten wrong. The margin on those three is captured
     * at TOP-UP time and only cross-checked against this rate as a plausibility
     * threshold ({@code ManualVoucherService.requireBonusRatioPlausible}), which
     * already reads the live, just-superseded row on the very next top-up. This
     * refuses explicitly rather than silently posting nothing, found by running
     * this against the real wallets rather than trusting the join described when
     * this method was planned.
     *
     * @param oldRateId the closed rate being corrected
     * @param asOfDate  the day the true rate was learned — the JOURNAL's own date
     * @param note      why: shown on the posted voucher's narration
     * @throws com.mangle.retailshopapp.apierror.OwnerApprovalRequiredException 422 — not the owner's login
     * @throws RateNotFoundException 404 — no such rate
     * @throws LedgerPostingException 422 — not yet superseded, a {@code BONUS_TOPUP}
     *         wallet with nothing to correct, or no {@code SALE} movement recorded
     *         under it at all
     */
    @Transactional
    public RateCorrection postRateCorrection(long oldRateId, LocalDate asOfDate, String note,
                                             Integer staffUserId, LocalDateTime when,
                                             Authentication authentication) {
        ownerGate.requireOwner(authentication, "post a rate correction");

        AccCommissionRate oldRate = ratesById.findById(oldRateId)
                .orElseThrow(() -> new RateNotFoundException(oldRateId));
        if (oldRate.getSupersededBy() == null) {
            throw new LedgerPostingException(
                    "rate " + oldRateId + " has not been superseded; there is nothing to correct "
                            + "it against. Supersede it with the true rate first.");
        }
        AccCommissionRate trueRate = ratesById.findById(oldRate.getSupersededBy())
                .orElseThrow(() -> new RateNotFoundException(oldRate.getSupersededBy()));

        RefRechargeRoute route = routes.findById(oldRate.getRouteCode())
                .orElseThrow(() -> new LedgerPostingException(
                        "no route " + oldRate.getRouteCode() + " for rate " + oldRateId));
        String floatAccount = route.floatAccountFor(oldRate.getOperatorCode());
        List<AccAccount> wallets = floatAccount == null
                ? List.of() : accounts.findByAccountCodeIn(List.of(floatAccount));
        if (wallets.isEmpty()) {
            throw new FloatAccountNotDerivableException(
                    oldRate.getOperatorCode(), oldRate.getRouteCode(), floatAccount);
        }
        AccAccount wallet = wallets.get(0);
        if (BONUS_TOPUP.equals(wallet.getFloatPattern())) {
            throw new LedgerPostingException(
                    oldRate.getOperatorCode() + "/" + oldRate.getRouteCode() + "'s margin is "
                            + "captured and checked at top-up time (ManualVoucherService), not at "
                            + "sale time (V37) — there is nothing for this endpoint to correct. "
                            + "Superseding the rate already fixed the next top-up's check.");
        }

        BigDecimal oldFraction = oldRate.rateAsFraction();
        BigDecimal trueFraction = trueRate.rateAsFraction();
        BigDecimal diff = BigDecimal.ZERO.setScale(2);
        for (SaleUnderRate sale : floatMovements.findSalesUnderRate(oldRateId)) {
            // Recomputed through the identical formula postCompletion used, not
            // read back from COST_DELTA — same WA, same amount, only the rate
            // differs, which is what keeps this correction's rounding identical
            // to the posting it corrects rather than a second formula that could
            // drift from it.
            BigDecimal costAtOldRate = FloatConsumption.of(
                    sale.getAmount(), oldFraction, sale.getAppliedWa()).costConsumed();
            BigDecimal costAtTrueRate = FloatConsumption.of(
                    sale.getAmount(), trueFraction, sale.getAppliedWa()).costConsumed();
            diff = diff.add(costAtOldRate.subtract(costAtTrueRate));
        }
        if (diff.signum() == 0) {
            throw new LedgerPostingException(
                    "no SALE movement is recorded under rate " + oldRateId + "; there is nothing "
                            + "to correct.");
        }

        // diff > 0: the true rate earns MORE commission than was recorded, so
        // less float than posted was actually consumed — give the float back
        // and recognise the extra commission. diff < 0 is the mirror: the true
        // rate earns less, so more float was actually consumed than posted.
        BigDecimal amount = diff.abs();
        String debitAccount = diff.signum() > 0 ? floatAccount : INC_RCHG_COMM;
        String creditAccount = diff.signum() > 0 ? INC_RCHG_COMM : floatAccount;

        VoucherDraft draft = new VoucherDraft(
                TYPE_JOURNAL,
                asOfDate,
                when,
                "Rate correction, %s/%s: %s%% -> %s%% (%s)".formatted(
                        oldRate.getOperatorCode(), oldRate.getRouteCode(),
                        oldRate.getRatePct(), trueRate.getRatePct(), note),
                SOURCE_CORRECTION,
                "acc_commission_rate#" + oldRateId,
                rateCorrectionKey(oldRateId),
                null,
                staffUserId,
                List.of(VoucherLeg.debit(debitAccount, amount), VoucherLeg.credit(creditAccount, amount)));

        PostedVoucher posted = ledger.post(draft);
        // ⚠ THE VOUCHER'S OWN DATE, NOT THE PARAMETER — found by hand, calling
        // this twice. On a replay (the same rate corrected a second time,
        // possibly with a different asOfDate typed by mistake) ledger.post
        // returns the ORIGINAL voucher and posts nothing new, so the response
        // must report what that voucher actually carries, not what this call
        // asked for — the same reasoning as reverseCompletion mirroring legs
        // rather than recomputing them.
        LocalDate postedAsOfDate = vouchers.findById(posted.voucherId())
                .map(AccVoucher::getVoucherDate)
                .orElse(asOfDate);
        return new RateCorrection(posted.voucherId(), debitAccount, creditAccount, amount, postedAsOfDate);
    }

    /** What {@link #postRateCorrection} posted, for the response to show rather than a client guess. */
    public record RateCorrection(long voucherId, String debitAccountCode, String creditAccountCode,
                                 BigDecimal amount, LocalDate asOfDate) {
    }

    /**
     * {@code CORRECTION:acc_commission_rate#<id>:RATE_CORRECTION} — keyed on the
     * closed rate, never on {@code asOfDate} or the amount, so retrying this call
     * (a double-click, a retried request) replays the first posting rather than
     * posting the correction twice.
     */
    static String rateCorrectionKey(long oldRateId) {
        return SOURCE_CORRECTION + ":acc_commission_rate#" + oldRateId + ":RATE_CORRECTION";
    }

    /**
     * Whether {@code rate}'s wallet would let {@link #postRateCorrection} through
     * — a read, for the rate-admin list to decide whether to offer "Correct" at
     * all (next-session-rates-screen.md follow-up), mirroring that method's own
     * {@code BONUS_TOPUP} refusal rather than a second rule that could drift from
     * it. Deliberately more forgiving than the write path: a route or wallet that
     * does not resolve is simply "not correctable" here, where {@code
     * postRateCorrection} would throw — this is a display flag, not a refusal with
     * a sentence to show.
     */
    public boolean isCorrectable(AccCommissionRate rate) {
        return routes.findById(rate.getRouteCode())
                .map(route -> route.floatAccountFor(rate.getOperatorCode()))
                .flatMap(floatAccount -> accounts.findByAccountCodeIn(List.of(floatAccount))
                        .stream().findFirst())
                .map(wallet -> !BONUS_TOPUP.equals(wallet.getFloatPattern()))
                .orElse(false);
    }

    /**
     * The correction already posted for {@code oldRateId}, if any — read back
     * from its voucher rather than learned by calling {@link #postRateCorrection}
     * again and reading its idempotent replay, which looks like a write from the
     * outside (next-session-rates-screen.md follow-up).
     *
     * <p>The amount is read off the first leg rather than re-derived: whichever
     * side carries it, {@code DR_AMOUNT} and {@code CR_AMOUNT} are the same
     * figure {@link #postRateCorrection} computed once, and reading it back is
     * what keeps this in step with whatever it actually posted.
     */
    public Optional<PostedCorrection> findPostedCorrection(long oldRateId) {
        return vouchers.findByIdempotencyKey(rateCorrectionKey(oldRateId)).map(voucher -> {
            BigDecimal amount = lines.findByVoucherIdOrderByLineNo(voucher.getVoucherId()).stream()
                    .findFirst()
                    .map(line -> line.getDrAmount().signum() > 0
                            ? line.getDrAmount() : line.getCrAmount())
                    .orElse(BigDecimal.ZERO);
            return new PostedCorrection(voucher.getVoucherId(), amount, voucher.getVoucherDate());
        });
    }

    /** What {@link #findPostedCorrection} read back, for {@code RateResponse} to show. */
    public record PostedCorrection(long voucherId, BigDecimal amount, LocalDate asOfDate) {
    }

    /**
     * {@code REFUND:rc_recharge#<id>:RESIDUAL} — keyed on the FAILED recharge.
     *
     * <p>Keyed on the failure rather than on the retry that may follow it,
     * because all three paths into {@link #postResidual} have a failed recharge
     * and only one of them has a retry. V29's unique key makes one failure
     * resolvable once, so this key is unique by the same guarantee.
     */
    static String residualKey(int failedRechargeId) {
        return SOURCE_REFUND + ":rc_recharge#" + failedRechargeId + ":RESIDUAL";
    }

    /** {@code RECHARGE_SALE:rc_recharge#<id>:TOPUP}, keyed on the failed recharge. */
    static String topUpKey(int failedRechargeId) {
        return SOURCE_RECHARGE_SALE + ":rc_recharge#" + failedRechargeId + ":TOPUP";
    }

    /**
     * {@code CORRECTION:rc_recharge#<id>:COMPLETION_REVERSED}.
     *
     * <p>A different source and a different stage from the completion it reverses,
     * which is what §5.4 says the {@code :STAGE} suffix is for: "delete-and-repost
     * reuses the same key; a correcting journal gets a different one, so both can
     * coexist."
     */
    static String reversalKey(int rechargeId) {
        return SOURCE_CORRECTION + ":rc_recharge#" + rechargeId + ":COMPLETION_REVERSED";
    }

    /**
     * The rate lookup and the arithmetic, exposed so the counter can show what a
     * completion WILL post before it posts it.
     *
     * @param wallet the float account this recharge draws on, so its
     *               {@code FLOAT_PATTERN} decides whether {@code r} and
     *               {@code WA} come from the rate table or from
     *               {@code acc_float_movement} (design-ledger.md §3.3, log
     *               §18/§19)
     * @throws NoCommissionRateException 422 with the operator's display name, so
     *         the counter can show "Airtel has no commission rate on file — add
     *         one to complete". Still required for a {@code BONUS_TOPUP} wallet
     *         even though its rate is forced to zero below — a missing row there
     *         is as much a config hole as for any other operator.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public FloatConsumption consumptionFor(RcRecharge recharge, RcOperator operator,
                                           RefRechargeRoute route, AccAccount wallet) {
        return computeConsumption(recharge, operator, route, wallet).consumption();
    }

    /**
     * One rate lookup feeding two callers: {@link #consumptionFor} (the public,
     * preview-facing form) and {@link #postCompletion} (which also needs
     * {@code appliedRateId} for the {@code acc_float_movement} row). Kept as one
     * query rather than two so they cannot drift on which row they used.
     */
    private record ConsumptionAndRate(FloatConsumption consumption, Long appliedRateId) {
    }

    private ConsumptionAndRate computeConsumption(RcRecharge recharge, RcOperator operator,
                                                   RefRechargeRoute route, AccAccount wallet) {
        // :rechargeDate, not today. §4.2: a recharge entered a day late must use
        // the rate that applied on the day it HAPPENED.
        LocalDate asOf = recharge.getRechargeDttm().toLocalDate();

        List<AccCommissionRate> found = rates.lookup(
                recharge.getOperatorCode(), route.getCode(), "*",
                recharge.getAmount(), asOf, PageRequest.of(0, 1));

        if (found.isEmpty()) {
            throw new NoCommissionRateException(operator.getDisplayName(),
                    recharge.getOperatorCode(), route.getCode());
        }

        BigDecimal rate;
        BigDecimal weightedAverageCost;
        Long appliedRateId;
        if (BONUS_TOPUP.equals(wallet.getFloatPattern())) {
            // §3.3: the operator's margin is already embedded in the face/cost
            // gap recorded at top-up time (ManualVoucherService.recordBatch) and
            // is recognised naturally through WA as the float is consumed.
            // Applying the DIRECT rate again here would double-count it.
            rate = BigDecimal.ZERO.setScale(8);
            weightedAverageCost = floatMovements.weightedAverageCostOf(wallet.getAccountCode());
            // The found row justified r = 0 (a config hole check) but its own
            // RATE_PCT was never read, so it was not "applied" in APPLIED_RATE_ID's
            // sense — recording it would claim a rate drove a commission it did
            // not drive.
            appliedRateId = null;
        } else {
            rate = found.get(0).rateAsFraction();
            weightedAverageCost = WA_AT_PARITY;
            appliedRateId = found.get(0).getRateId();
        }

        // The rate applies to the RECHARGE amount, never to the surcharge: the
        // operator pays commission on what it delivered, and the surcharge is the
        // shop's own charge that the operator knows nothing about.
        FloatConsumption consumption = FloatConsumption.of(recharge.getAmount(), rate, weightedAverageCost);
        return new ConsumptionAndRate(consumption, appliedRateId);
    }

    /**
     * {@code <SOURCE_TYPE>:<table>#<id>:<STAGE>} (design-ledger.md §5.4).
     *
     * <p>§5.4's format is authoritative over log §7.2's shorthand
     * ({@code rc_txn_header#<id>:SETTLE}), which omits the source prefix. The
     * {@code :STAGE} suffix is what lets a delete-and-repost reuse the same key
     * while a correcting journal gets a different one.
     */
    static String settlementKey(int paymentId) {
        return SOURCE_RECHARGE_SALE + ":rc_txn_header#" + paymentId + ":SETTLED";
    }

    static String completionKey(int rechargeId) {
        return SOURCE_RECHARGE_SALE + ":rc_recharge#" + rechargeId + ":COMPLETED";
    }
}
