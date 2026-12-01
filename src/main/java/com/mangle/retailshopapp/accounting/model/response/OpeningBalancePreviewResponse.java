package com.mangle.retailshopapp.accounting.model.response;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * {@code ?dryRun=true}'s body (endpoint 18, design-ledger-api.md §1.5) — the
 * exact journal and reconciliation rows the real call would write, read back
 * from a transaction that is about to be rolled back rather than assembled from
 * the request.
 *
 * <p>⚠ {@code voucher.sealedAt} IS NON-NULL HERE TOO, which looks odd for
 * something that is about to vanish. It is correct: inside the still-open
 * transaction the draft really was inserted, sealed (V23 trigger 1 ran and
 * passed), and read back — {@code dryRun} decides whether that transaction
 * commits afterwards, not whether the steps happened. A null {@code sealedAt}
 * here would mean the triggers were never actually exercised, which is the one
 * thing a preview exists to prove before the owner commits to it.
 *
 * @param reconciliations one row per {@code IS_RECONCILABLE} account this call
 *                         would post against, in the same order
 *                         {@code AccAccountRepository.findByReconcilableTrueAndActiveTrueOrderBySortOrder}
 *                         returns them — every one should show
 *                         {@code varianceAmount = 0.00}, because the opening
 *                         voucher posts exactly the counted figure; anything
 *                         else is a defect in the computation, not a real
 *                         variance to explain
 */
public record OpeningBalancePreviewResponse(
        LocalDate openingDate,
        VoucherResponse voucher,
        List<ReconciliationPreview> reconciliations) {

    public record ReconciliationPreview(
            String accountCode,
            BigDecimal countedAmount,
            BigDecimal ledgerAmount,
            BigDecimal varianceAmount) {
    }
}
