package com.mangle.retailshopapp.recharge.model.response;

/**
 * Both halves of a close-and-supersede write
 * (next-session-rates-screen.md, backend scope 4's {@code POST .../supersede}).
 *
 * <p>Both rows, not just the new one: the screen replaces the row in place
 * with its now-closed predecessor and the new open row, and a refetch of the
 * whole list is explicitly NOT needed for this write (unlike #16's stale-tally
 * problem).
 */
public record SupersedeRateResponse(RateResponse closed, RateResponse opened) {
}
