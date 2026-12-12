package com.mangle.retailshopapp.accounting;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import com.mangle.retailshopapp.accounting.model.AccAccount;
import com.mangle.retailshopapp.accounting.model.AccFloatMovement;
import com.mangle.retailshopapp.accounting.model.AccReconciliation;
import com.mangle.retailshopapp.accounting.model.AccVoucher;
import com.mangle.retailshopapp.accounting.model.request.OpeningBalanceRequest;
import com.mangle.retailshopapp.accounting.model.response.OpeningBalancePreviewResponse;
import com.mangle.retailshopapp.accounting.model.response.OpeningBalancePreviewResponse.ReconciliationPreview;
import com.mangle.retailshopapp.accounting.model.response.VoucherResponse;
import com.mangle.retailshopapp.accounting.repo.AccAccountRepository;
import com.mangle.retailshopapp.accounting.repo.AccFloatMovementRepository;
import com.mangle.retailshopapp.accounting.repo.AccReconciliationRepository;
import com.mangle.retailshopapp.accounting.repo.AccVoucherLineRepository;
import com.mangle.retailshopapp.accounting.repo.AccVoucherRepository;
import com.mangle.retailshopapp.credit.repo.RcCreditReqRepository;
import com.mangle.retailshopapp.customer.repo.CustomerTripLedgerRepository;
import com.mangle.retailshopapp.recharge.model.AccCommissionRate;
import com.mangle.retailshopapp.recharge.repo.AccCommissionRateRepository;
import com.mangle.retailshopapp.settings.SettingService;

/**
 * Endpoint 18 — {@code POST /accounts/opening-balances} (design-ledger-api.md
 * §1.5). The go-live call: one {@code JOURNAL} with {@code SOURCE_TYPE =
 * 'OPENING'}, one leg per nonzero opening balance, the residual to
 * {@code OWNERS_EQUITY}, one {@code acc_reconciliation} row per reconcilable
 * account, and one {@code acc_float_movement} per float — all in one
 * transaction, because a partial opening (balances with no evidence, or floats
 * with nothing valuing them) is the worst possible state (§2 of this design's
 * table).
 *
 * <h2>Nine counted figures; everything else computed, live, never a literal</h2>
 *
 * {@link #requiredCountedKeys} is read from the chart of accounts at call time
 * rather than hardcoded — deliberately, because design-ledger-api.md §1.5's own
 * example JSON writes {@code "FLOAT_JIO"} where V21 actually seeds
 * {@code FLOAT_RJIO}. Hardcoding the spec's account codes a second time would
 * have reproduced that exact mismatch as a 422 on the real call.
 *
 * <h2>Why there is no {@code acc_float_batch} for an opening float, though
 * design-ledger.md §7.1 says "one per operator"</h2>
 *
 * {@code uk_fbatch_voucher} is unique on {@code TOPUP_VOUCHER_ID} ALONE, across
 * every account — at most one batch may ever reference one voucher. Four
 * floats sharing the single opening voucher would make the second, third and
 * fourth {@code INSERT} fail that constraint outright. A batch also means,
 * structurally, a PURCHASE: a specific deal with a vendor reference and an
 * IMPS fee — which an opening balance is not. {@code ref_float_movement_type}
 * already has the mechanism built for exactly this case:
 * {@code MOVEMENT_TYPE = 'ADJUST'} ("Reconciliation adjustment"), and
 * {@code ck_fmov_topup} only demands a {@code BATCH_ID} when the type is
 * {@code TOPUP}. So each float gets one {@code acc_float_movement} row,
 * {@code ADJUST}, {@code BATCH_ID} null, sharing the one opening voucher —
 * which establishes the weighted-average baseline
 * ({@code SUM(COST_DELTA)/SUM(FACE_DELTA)}) a real top-up or sale can read from
 * day one, without inventing a purchase that never happened.
 *
 * <h2>{@code UPI_CLEARING} always opens at exactly ₹0.00</h2>
 *
 * recharge-technical-decisions.md §2.6 and §9.2 both close this: the legacy
 * bank-pseudo-customer residue (₹49,211 across three accounts) never enters
 * the ledger at all, so there is no remainder and no write-off line, and
 * nothing in any table records "UPI collected but not yet swept" from BEFORE
 * the ledger existed. If the owner knows of a genuinely unswept amount from the
 * last trading day, that is a correcting {@code JOURNAL} after opening (the
 * same answer §13.2 gives the ₹120 water drift), never an invented opening
 * figure.
 *
 * <h2>Opening cost for a {@code BONUS_TOPUP} float: the configured rate, not parity</h2>
 *
 * ⚠ Revised 2026-12-11 (log §29) — the original rule here was design-ledger.md
 * R5's fallback, "if cost is unknown, set {@code COST_PAID = FACE_ADDED}", applied
 * unconditionally: this call took one number per float and used it as both
 * {@code FACE_DELTA} and {@code COST_DELTA}, so the two were equal by construction.
 * That is still correct for a {@code TXN_RATE} wallet (A1Topup) — cost equals face
 * there always, by definition (pattern 2). It was found to be the WRONG default
 * for a {@code BONUS_TOPUP} wallet (Airtel/Vi/Jio): opening one at parity bakes a
 * permanent drag into {@code SUM(COST_DELTA)/SUM(FACE_DELTA)} that no later
 * top-up or sale can undo on its own (weighted-average cost only moves on a new
 * acquisition, never on consumption) — rehearsing go-live, FLOAT_ARTL's opening
 * ₹1,200 at parity blended with one real ₹2,000→₹2,060 top-up to understate every
 * subsequent sale's commission (₹3.66 instead of ₹5.97 on a ₹199 recharge),
 * indefinitely, not just "the first batch."
 *
 * <p><b>Decided (owner, 2026-12-11):</b> for a {@code BONUS_TOPUP} float,
 * {@code COST_DELTA} is derived from {@code acc_commission_rate}'s currently
 * effective {@code DIRECT} rate for that operator — {@code cost = faceAmount ÷
 * (1 + rate)}, the same inverse {@code ManualVoucherService.expectedCostPaid}
 * uses — rather than left at parity. This is a deliberate departure from R5's
 * "say so; do not estimate it": the business' commission terms with these
 * operators are stable across years, so the currently-effective rate is the best
 * available figure for an unrecorded historical bonus, and is preferred over a
 * guaranteed-wrong parity default. It still falls back to parity when the float
 * has no operator code, or the operator has no rate on file as of the opening
 * date — there is nothing to estimate from there, and parity remains an honest
 * "unknown" rather than a second guess.
 */
@Service
public class OpeningBalanceService {

    public static final String SOURCE_OPENING = "OPENING";
    static final String VOUCHER_TYPE_JOURNAL = "JOURNAL";
    static final String MOVEMENT_ADJUST = "ADJUST";
    /** {@code ref_float_pattern}: bonus face value on top-up (FRD §7.2.1, V21:193) — same
     *  constant as {@code ManualVoucherService.BONUS_TOPUP}, kept local per this package's
     *  existing convention (see {@code RechargeLedgerPostings}'s own copy). */
    static final String BONUS_TOPUP = "BONUS_TOPUP";
    /** {@code acc_commission_rate.ROUTE_CODE} — the one route a BONUS_TOPUP wallet's
     *  operator sells through (V37), matching {@code ManualVoucherService.lookupDirectRate}. */
    private static final String ROUTE_DIRECT = "DIRECT";

    static final String ACCOUNT_AR_RECHARGE = "AR_RECHARGE";
    static final String ACCOUNT_ADV_RECHARGE = "ADV_RECHARGE";
    static final String ACCOUNT_AR_WATER = "AR_WATER";
    static final String ACCOUNT_ADV_WATER = "ADV_WATER";
    static final String ACCOUNT_OWNERS_EQUITY = "OWNERS_EQUITY";

    private static final String UPI_CLEARING = "UPI_CLEARING";

    /**
     * Reconcilable accounts that open at a KNOWN figure rather than a counted
     * one: the three tills are swept every night (so zero is a fact, not an
     * estimate), and {@code UPI_CLEARING} carries nothing forward — see the
     * class comment. Excluded from {@link #requiredCountedKeys}.
     */
    private static final Set<String> KNOWN_RECONCILABLE = Set.of(
            "CASH_WATER", "CASH_RECHARGE", "CASH_TICKET", UPI_CLEARING);

    private static final BigDecimal ZERO = new BigDecimal("0.00");

    private final AccAccountRepository accounts;
    private final AccVoucherRepository vouchers;
    private final AccVoucherLineRepository voucherLines;
    private final AccReconciliationRepository reconciliations;
    private final AccFloatMovementRepository floatMovements;
    private final LedgerPostingService postings;
    private final RcCreditReqRepository creditRequests;
    private final CustomerTripLedgerRepository tripLedgers;
    private final AccCommissionRateRepository commissionRates;
    private final SettingService settings;
    private final Clock clock;

    public OpeningBalanceService(AccAccountRepository accounts,
                                 AccVoucherRepository vouchers,
                                 AccVoucherLineRepository voucherLines,
                                 AccReconciliationRepository reconciliations,
                                 AccFloatMovementRepository floatMovements,
                                 LedgerPostingService postings,
                                 RcCreditReqRepository creditRequests,
                                 CustomerTripLedgerRepository tripLedgers,
                                 AccCommissionRateRepository commissionRates,
                                 SettingService settings,
                                 Clock clock) {
        this.accounts = accounts;
        this.vouchers = vouchers;
        this.voucherLines = voucherLines;
        this.reconciliations = reconciliations;
        this.floatMovements = floatMovements;
        this.postings = postings;
        this.creditRequests = creditRequests;
        this.tripLedgers = tripLedgers;
        this.commissionRates = commissionRates;
        this.settings = settings;
        this.clock = clock;
    }

    // ==================================================================
    // The real post
    // ==================================================================

    /**
     * Posts the opening journal, writes the reconciliation and float-movement
     * rows, and records D — or, if an {@code OPENING} voucher already exists,
     * writes nothing and returns it with {@code replayed = true} (§1.5's 409).
     */
    @Transactional
    public VoucherResponse open(OpeningBalanceRequest request, Integer staffUserId) {
        Optional<VoucherResponse> existing = existingOpeningInThisTransaction();
        if (existing.isPresent()) {
            return existing.get();
        }

        Plan plan = plan(request, staffUserId);
        long voucherId = postings.post(plan.draft()).voucherId();
        writeFloatMovements(plan, voucherId);
        writeReconciliations(plan, voucherId, request.openingDate(), staffUserId);
        settings.setLedgerOpeningDate(request.openingDate(), staffUserId);
        return responseFor(voucherId, false);
    }

    /**
     * ⚠ A FRESH READ-ONLY TRANSACTION, for the controller's duplicate-key catch
     * — the race between two concurrent first-posts, not the ordinary retry
     * {@link #existingOpeningInThisTransaction} already catches before anything
     * is written. Same shape as {@code ManualVoucherService.replayed}.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<VoucherResponse> replayed() {
        return existingOpeningInThisTransaction();
    }

    // ==================================================================
    // The dry run
    // ==================================================================

    /**
     * Runs the identical code path and rolls back. {@code TransactionAspectSupport}
     * rather than {@code TransactionTemplate}, because every other write in this
     * service is declarative {@code @Transactional} and a mixed style would be a
     * second thing to keep in step for no behavioural gain — {@code setRollbackOnly}
     * marks the transaction, it does not alter control flow, so the method can
     * still build and return its response normally.
     */
    @Transactional
    public OpeningBalancePreviewResponse preview(OpeningBalanceRequest request, Integer staffUserId) {
        Optional<AccVoucher> existing = vouchers.findFirstBySourceTypeOrderByVoucherId(SOURCE_OPENING);
        if (existing.isPresent()) {
            throw new LedgerPostingException("the ledger was already opened on "
                    + existing.get().getVoucherDate() + " (voucher #" + existing.get().getVoucherId()
                    + "). There is nothing left to preview — GET /vouchers/" + existing.get().getVoucherId()
                    + " to see what was posted.");
        }

        Plan plan = plan(request, staffUserId);
        long voucherId = postings.post(plan.draft()).voucherId();
        List<ReconciliationPreview> previews = previewReconciliations(plan, voucherId);
        VoucherResponse voucherResponse = responseFor(voucherId, false);

        TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
        return new OpeningBalancePreviewResponse(request.openingDate(), voucherResponse, previews);
    }

    // ==================================================================
    // Building the draft — shared by open() and preview()
    // ==================================================================

    private record Plan(VoucherDraft draft, List<AccAccount> reconcilableAccounts,
                        Map<String, BigDecimal> countedByAccount) {
    }

    private Plan plan(OpeningBalanceRequest request, Integer staffUserId) {
        requireNotInFuture(request.openingDate());

        // 422: the ledger must have nothing in it but a possible OPENING
        // voucher — checked separately above — before this call.
        if (vouchers.existsBySourceTypeNot(SOURCE_OPENING)) {
            throw new LedgerPostingException(
                    "the ledger already has activity that is not the opening journal. "
                            + "The opening journal must be the ledger's first entry — posting it "
                            + "now would double-count whatever came first.");
        }

        List<AccAccount> reconcilableAccounts = accounts.findByReconcilableTrueAndActiveTrueOrderBySortOrder();
        Set<String> required = requiredCountedKeys(reconcilableAccounts);
        validateCountedKeys(request.counted(), required);

        Map<String, BigDecimal> countedByAccount = new java.util.HashMap<>();
        for (Map.Entry<String, BigDecimal> e : request.counted().entrySet()) {
            countedByAccount.put(e.getKey(), paise(e.getValue()));
        }

        List<VoucherLeg> legs = new ArrayList<>();
        BigDecimal totalDr = ZERO;
        BigDecimal totalCr = ZERO;

        // The nine (or however many) counted asset accounts: every one of
        // them is an ASSET, so a positive opening balance is a debit.
        for (Map.Entry<String, BigDecimal> e : countedByAccount.entrySet()) {
            BigDecimal amount = e.getValue();
            if (amount.signum() == 0) {
                continue;
            }
            require(amount.signum() > 0, e.getKey() + " cannot be counted as a negative amount: "
                    + amount + ". A cash or bank balance is never negative; if a float's portal "
                    + "genuinely reads negative, that is a conversation with the operator, not an "
                    + "opening figure.");
            legs.add(VoucherLeg.debit(e.getKey(), amount));
            totalDr = totalDr.add(amount);
        }

        // AR_RECHARGE / ADV_RECHARGE, per customer, split by sign and never
        // netted (log §14.2's past mistake).
        for (Object[] row : creditRequests.netBalanceByCustomer(settings.ledgerCustomerIds())) {
            Integer custId = (Integer) row[0];
            BigDecimal net = paise((BigDecimal) row[1]);
            if (net.signum() < 0) {
                BigDecimal owed = net.negate();
                legs.add(VoucherLeg.debit(ACCOUNT_AR_RECHARGE, owed).withParty(custId));
                totalDr = totalDr.add(owed);
            } else {
                legs.add(VoucherLeg.credit(ACCOUNT_ADV_RECHARGE, net).withParty(custId));
                totalCr = totalCr.add(net);
            }
        }

        // AR_WATER / ADV_WATER, per customer, from the balance_amount cache
        // (log §13.2) rather than the credit/deposit chain.
        for (Object[] row : tripLedgers.latestNonZeroBalancePerCustomer()) {
            Integer custId = (Integer) row[0];
            BigDecimal balance = paise((BigDecimal) row[1]);
            if (balance.signum() > 0) {
                legs.add(VoucherLeg.debit(ACCOUNT_AR_WATER, balance).withParty(custId));
                totalDr = totalDr.add(balance);
            } else {
                BigDecimal advance = balance.negate();
                legs.add(VoucherLeg.credit(ACCOUNT_ADV_WATER, advance).withParty(custId));
                totalCr = totalCr.add(advance);
            }
        }

        // The residual that makes the journal balance (§7.1). Skipped only in
        // the practically-impossible case that assets and liabilities already
        // net to exactly zero, since ck_line_nonzero refuses a zero leg.
        BigDecimal residual = totalDr.subtract(totalCr);
        if (residual.signum() > 0) {
            legs.add(VoucherLeg.credit(ACCOUNT_OWNERS_EQUITY, residual));
        } else if (residual.signum() < 0) {
            legs.add(VoucherLeg.debit(ACCOUNT_OWNERS_EQUITY, residual.negate()));
        }

        LocalDateTime now = LocalDateTime.now(clock);
        String narration = request.note() == null || request.note().isBlank()
                ? "Opening balances at go-live, counted by the owner"
                : request.note();

        VoucherDraft draft = new VoucherDraft(
                VOUCHER_TYPE_JOURNAL, request.openingDate(), now, narration,
                SOURCE_OPENING, null, idempotencyKeyFor(request.openingDate()), null,
                staffUserId, legs);

        return new Plan(draft, reconcilableAccounts, countedByAccount);
    }

    /**
     * Every {@code IS_RECONCILABLE} account except the ones whose opening
     * figure is a known fact rather than something to count — see
     * {@link #KNOWN_RECONCILABLE} and the class comment on {@code UPI_CLEARING}.
     */
    private Set<String> requiredCountedKeys(List<AccAccount> reconcilableAccounts) {
        Set<String> required = new LinkedHashSet<>();
        for (AccAccount account : reconcilableAccounts) {
            if (!KNOWN_RECONCILABLE.contains(account.getAccountCode())) {
                required.add(account.getAccountCode());
            }
        }
        return required;
    }

    private void validateCountedKeys(Map<String, BigDecimal> counted, Set<String> required) {
        Set<String> missing = new TreeSet<>(required);
        missing.removeAll(counted.keySet());
        require(missing.isEmpty(), "counted is missing: " + missing
                + ". Every reconcilable account that cannot be computed must be named.");

        Set<String> unexpected = new TreeSet<>(counted.keySet());
        unexpected.removeAll(required);
        require(unexpected.isEmpty(), "counted names account(s) this call does not take: "
                + unexpected + ". Either they are not reconcilable accounts, or they are ones "
                + "this call computes itself (the cash tills and UPI_CLEARING) rather than counts.");
    }

    // ==================================================================
    // Float movements and reconciliation rows — written after the voucher
    // ==================================================================

    private void writeFloatMovements(Plan plan, long voucherId) {
        LocalDateTime now = LocalDateTime.now(clock);
        for (AccAccount account : plan.reconcilableAccounts()) {
            if (account.getFloatPattern() == null) {
                continue;
            }
            BigDecimal amount = plan.countedByAccount().get(account.getAccountCode());
            if (amount == null || amount.signum() == 0) {
                continue;
            }
            AccFloatMovement movement = new AccFloatMovement();
            movement.setAccountCode(account.getAccountCode());
            movement.setMovementType(MOVEMENT_ADJUST);
            movement.setFaceDelta(amount);
            movement.setCostDelta(openingCostFor(account, amount));
            movement.setBatchId(null);
            movement.setVoucherId(voucherId);
            movement.setMovedAt(now);
            movement.setNote("Opening balance");
            floatMovements.saveAndFlush(movement);
        }
    }

    /**
     * {@code COST_DELTA} for one float's opening {@code ADJUST} row — parity
     * (equal to face) for a {@code TXN_RATE} wallet, always correct there by
     * definition, or for a {@code BONUS_TOPUP} wallet with no operator/rate to
     * estimate from. For a {@code BONUS_TOPUP} wallet WITH a configured
     * {@code DIRECT} rate, the inverse {@code ManualVoucherService.expectedCostPaid}
     * uses: {@code faceAmount ÷ (1 + rate)} — see the class doc's "Opening cost
     * for a BONUS_TOPUP float" section for why parity was replaced here.
     *
     * <p>⚠ The lookup's {@code asOf} is {@code LocalDate.now(clock)} — the day
     * this estimate is actually computed — NEVER {@code openingDate}. Found live
     * (log §29, 2026-12-11): {@code acc_commission_rate}'s {@code EFFECTIVE_FROM}
     * is always the seeding migration's own run date (never backdated to D — the
     * migration table's rule is "no sale can post before the opening journal
     * exists, so an earlier effective date cannot misdate anything"), so looking
     * the rate up as of a historical {@code openingDate} finds nothing whenever
     * the ledger is (re)opened for a date earlier than the day its migrations
     * actually ran — exactly what redoing this rehearsal against a freshly
     * reseeded database does — and silently falls back to parity, defeating this
     * whole change. We are substituting the CURRENTLY effective rate as a stand-in
     * for an unknowable historical one, so "currently effective" has to mean
     * today, not the date being opened for.
     */
    private BigDecimal openingCostFor(AccAccount account, BigDecimal faceAmount) {
        if (!BONUS_TOPUP.equals(account.getFloatPattern()) || account.getOperatorCode() == null) {
            return faceAmount;
        }
        List<AccCommissionRate> found = commissionRates.lookup(account.getOperatorCode(), ROUTE_DIRECT,
                "*", faceAmount, LocalDate.now(clock), PageRequest.of(0, 1));
        if (found.isEmpty()) {
            return faceAmount;
        }
        BigDecimal rate = found.get(0).rateAsFraction();
        return faceAmount.divide(BigDecimal.ONE.add(rate), 2, RoundingMode.HALF_UP);
    }

    private void writeReconciliations(Plan plan, long voucherId, LocalDate openingDate,
                                      Integer staffUserId) {
        LocalDateTime now = LocalDateTime.now(clock);
        for (AccAccount account : plan.reconcilableAccounts()) {
            BigDecimal amount = plan.countedByAccount().getOrDefault(account.getAccountCode(), ZERO);
            AccReconciliation recon = new AccReconciliation();
            recon.setAccountCode(account.getAccountCode());
            recon.setReconDate(openingDate);
            recon.setCountedAmount(amount);
            // The ledger figure IS the counted figure: the voucher just posted
            // exactly this amount, so the two agree by construction — this is
            // the first reconciliation, not a check of one (§7.1).
            recon.setLedgerAmount(amount);
            if (account.getFloatPattern() != null) {
                recon.setFaceCounted(amount);
                recon.setFaceLedger(amount);
            }
            recon.setNote("Opening balance, counted by the owner");
            recon.setClosedAt(now);
            recon.setClosedBy(staffUserId);
            reconciliations.saveAndFlush(recon);
        }
    }

    private List<ReconciliationPreview> previewReconciliations(Plan plan, long voucherId) {
        List<ReconciliationPreview> previews = new ArrayList<>();
        for (AccAccount account : plan.reconcilableAccounts()) {
            BigDecimal amount = plan.countedByAccount().getOrDefault(account.getAccountCode(), ZERO);
            previews.add(new ReconciliationPreview(account.getAccountCode(), amount, amount, ZERO));
        }
        return previews;
    }

    // ==================================================================
    // Plumbing
    // ==================================================================

    private Optional<VoucherResponse> existingOpeningInThisTransaction() {
        return vouchers.findFirstBySourceTypeOrderByVoucherId(SOURCE_OPENING)
                .map(v -> responseFor(v.getVoucherId(), true));
    }

    private VoucherResponse responseFor(long voucherId, boolean replayed) {
        AccVoucher voucher = vouchers.findById(voucherId).orElseThrow(
                () -> new IllegalStateException("voucher " + voucherId + " vanished after posting"));
        return VoucherResponse.from(
                voucher, voucherLines.findByVoucherIdOrderByLineNo(voucherId), replayed);
    }

    private static String idempotencyKeyFor(LocalDate openingDate) {
        return SOURCE_OPENING + ":" + openingDate;
    }

    private void requireNotInFuture(LocalDate date) {
        LocalDate today = LocalDate.now(clock);
        require(!date.isAfter(today), "openingDate " + date + " is in the future (today is "
                + today + "). The opening call records a date that has already arrived.");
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
