package com.mangle.retailshopapp.recharge.model.response;

import java.time.LocalDate;

import com.mangle.retailshopapp.recharge.model.RcDishtvDtls;

/**
 * A known TV connection (§3.2 endpoint #3, extended by
 * next-session-tv-connections.md §2 for add/edit/retire). 458 of them.
 *
 * <p>No {@code customerId}: §4.6 assigns that column and its backfill to V18,
 * which is cutover work, and the match covers only 89 of 458 rows anyway. §4.6 is
 * clear that this is the right model regardless — "staff still pick a CONNECTION;
 * the customer link is advisory." No endpoint built here reads or writes it
 * either, so it is still absent here rather than wired up as read-only.
 *
 * <p>{@code retiredOn}/{@code retiredReason} are null for an active connection.
 */
public record TvConnectionResponse(
        String connectionNumber,
        String operatorCode,
        String name,
        String contactNumber,
        String whatsappNumber,
        boolean active,
        LocalDate retiredOn,
        String retiredReason) {

    public static TvConnectionResponse from(RcDishtvDtls d) {
        return new TvConnectionResponse(d.getDishtvNo(), d.getDishtvTyp(), d.getName(),
                d.getContactNum(), d.getWhatsappNum(), d.isActive(), d.getRetiredOn(),
                d.getRetiredReason());
    }
}
