package com.mangle.retailshopapp.accounting.model.request;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * The go-live call (endpoint 18, design-ledger-api.md §1.5).
 *
 * <p><b>This call is what makes {@code openingDate} D</b> — nothing in any
 * migration needs to know it in advance (design-ledger.md §7.1). It is written
 * to {@code rc_setting['ledger.opening.date']} as a byproduct of a real post,
 * never of a dry run.
 *
 * <p>{@code counted} carries exactly the figures nobody can compute: every
 * {@code IS_RECONCILABLE} account that is not a fact by construction. That
 * excludes the three cash tills ({@code CASH_WATER}/{@code CASH_RECHARGE}/
 * {@code CASH_TICKET}, which are zero because the tills are swept every night)
 * and {@code UPI_CLEARING} (which carries nothing forward — log §2.6/§9.2: the
 * legacy bank-pseudo-customer residue never enters the ledger, so there is no
 * remainder to open it with). {@link OpeningBalanceService} computes that
 * required set LIVE from the chart of accounts rather than this record naming
 * them, because design-ledger-api.md §1.5's own example JSON writes
 * {@code "FLOAT_JIO"} where the chart of accounts actually seeds
 * {@code FLOAT_RJIO} (V21) — a spec-versus-reality mismatch this service must
 * not repeat by hardcoding the wrong name a second time.
 *
 * <p>⚠ ONE NUMBER PER FLOAT, NOT A COST/FACE PAIR. design-domain.md §7.2: "if
 * cost is unknown, set {@code COST_PAID = FACE_ADDED}. Consequence: the first
 * batch's commission is understated by exactly the unrecorded bonus. Say so; do
 * not estimate it." The single figure here is both the face value an operator
 * portal shows and the cost basis the ledger opens the float at — which is also
 * why the pattern-1 (bonus-on-topup) exemption endpoint 19 needs for Airtel and
 * Vi (log §18, 2026-11-23) cannot arise here: cost and face are the same number
 * by construction, not by a guard that happens to pass.
 *
 * @param openingDate the accounting date this call becomes D
 * @param counted     {@code ACCOUNT_CODE -> counted amount}, exactly the
 *                    required set — see {@link OpeningBalanceService}
 * @param note        one narration for the whole call, carried onto the
 *                    voucher and onto every {@code acc_reconciliation} row this
 *                    posts; optional
 */
public record OpeningBalanceRequest(
        @NotNull(message = "openingDate is required: this call is what makes that date D")
        LocalDate openingDate,

        @NotEmpty(message = "counted is required and must name every account that cannot be "
                + "computed — see GET /accounts?manualOnly=false&type=ASSET for the candidates, "
                + "or read the 409/422 this call returns for the exact set it still needs")
        Map<String, BigDecimal> counted,

        @Size(max = 255, message = "a note is at most 255 characters")
        String note) {
}
