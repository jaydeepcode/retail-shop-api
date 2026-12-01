package com.mangle.retailshopapp.recharge.model.request;

import jakarta.validation.constraints.Size;

/**
 * Edit a TV connection's contact details (next-session-tv-connections.md §2).
 *
 * <p>⚠ NO {@code operatorCode} OR {@code dishtvNo} FIELD AT ALL, not even
 * optional (§20.11) — both are what the connection IS; changing either means
 * adding a new connection and retiring this one, never an update. Enforced by
 * this DTO simply having no such field for either to bind to, not by a
 * runtime check that could be bypassed.
 *
 * <p>All three fields are a full replacement of the connection's current
 * values, matching the editor screen (TvEdit.dc.html), which always shows and
 * resubmits the current values rather than a partial patch. A blank or absent
 * value clears the column.
 */
public record EditTvConnectionRequest(

        @Size(max = 45, message = "a contact number is at most 45 characters")
        String contactNum,

        @Size(max = 45, message = "a name is at most 45 characters")
        String name,

        @Size(max = 45, message = "a WhatsApp number is at most 45 characters")
        String whatsappNum) {
}
