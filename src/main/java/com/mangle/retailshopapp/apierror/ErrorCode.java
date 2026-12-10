package com.mangle.retailshopapp.apierror;

/**
 * The stable machine-readable error codes (design-api.md §8.4).
 *
 * <p>⚠ THESE NAMES ARE A CONTRACT. §8.4: "{@code message} is for humans and may
 * be reworded freely; {@code code} may not." The reason is concrete rather than
 * stylistic — a keyboard-driven counter has to decide WHERE TO PUT THE CURSOR
 * when a settle is refused, and it cannot do that from prose. Renaming a constant
 * here breaks a screen silently.
 */
public enum ErrorCode {

    // 400
    INVALID_REQUEST,
    INVALID_FINANCIAL_YEAR,

    // 404
    RECHARGE_NOT_FOUND,
    PAYMENT_NOT_FOUND,
    CUSTOMER_NOT_FOUND,
    UNKNOWN_OPERATOR,
    UNKNOWN_ROUTE,
    BOOKING_NOT_FOUND,
    TV_CONNECTION_NOT_FOUND,
    ACCOUNT_NOT_FOUND,

    // 404 - the rate-admin screen (next-session-rates-screen.md)
    RATE_NOT_FOUND,

    // 409
    ILLEGAL_STATUS_TRANSITION,
    FAILURE_ALREADY_RESOLVED,
    DUPLICATE_RETRY,
    CONCURRENT_MODIFICATION,
    DUPLICATE_CUSTOMER_MOBILE,
    DATA_INTEGRITY_VIOLATION,

    // 422
    LINES_DO_NOT_SUM,
    CREDIT_REQUIRES_CUSTOMER,
    UPI_REQUIRES_REFERENCE,
    INVALID_TENDER,
    UNSETTLED_DIFFERENCE,
    REFUND_MODE_NOT_AVAILABLE,
    TOO_MANY_CREDIT_LINES,
    NO_COMMISSION_RATE,
    FLOAT_ACCOUNT_NOT_DERIVABLE,

    // 422 - ticket booking (design-ticket-booking.md §4). Added to THIS enum
    // rather than a second one: §8.4's "these names are a contract" holds across
    // the whole surface, and a counter deciding where to put the cursor cannot do
    // it from two vocabularies.
    TICKET_FUNDING_MISMATCH,
    UNKNOWN_FUNDING_ACCOUNT,
    INVALID_PASSENGER_COUNT,
    INVALID_COMMISSION,

    // 422 - the ledger's posting rules (next-session-s5.md item 5). Two codes,
    // not one per refusal and not twenty: LEDGER_POSTING_REFUSED carries every
    // malformed or unbalanced draft, where the sentence is the whole of what a
    // client can act on, while VOUCHER_LOCKED_BY_RECONCILIATION is the one
    // refusal with a DIFFERENT next action — the day is sealed, so the route is
    // a correcting JOURNAL rather than a delete-and-repost (FRD 8.3), and
    // ticket-corrections.md has the ticket module choosing between exactly
    // those two mechanisms.
    LEDGER_POSTING_REFUSED,
    VOUCHER_LOCKED_BY_RECONCILIATION,

    // 422 - the reports (next-session-s7-reports.md, decided 2026-12-03). A P&L
    // for a range before D would report invented profit (design-ledger.md §7.3),
    // and "D does not exist yet" is the same refusal rather than a separate one:
    // the error names the missing POST /accounts/opening-balances call either way.
    PNL_RANGE_BEFORE_OPENING,

    // 422 - the rate-admin screen (next-session-rates-screen.md, "Owner-only
    // gating"). A rate change is rare and consequential enough that only the
    // owner's own login may supersede or correct one; 422 rather than 403
    // because AuthInterceptor.ts treats any 403 as an expired token and retries
    // once, which would waste a round trip on a problem a fresh token can't fix.
    OWNER_APPROVAL_REQUIRED,

    // 500
    INTERNAL_ERROR
}
