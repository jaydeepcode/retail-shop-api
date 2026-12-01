package com.mangle.retailshopapp.recharge.model.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Add a TV connection (next-session-tv-connections.md §2).
 *
 * <p>⚠ NO FORMAT VALIDATION on {@code dishtvNo} beyond its column width
 * (§20.6): box number length varies by operator with no universal rule, so a
 * hard constraint here would reject a legitimate number for at least one
 * operator. {@code contactNum}/{@code name}/{@code whatsappNum} are free text
 * for the same reason (§20.9).
 */
public record AddTvConnectionRequest(

        @NotBlank(message = "a connection number is required")
        @Size(max = 12, message = "a connection number is at most 12 characters")
        String dishtvNo,

        @NotBlank(message = "an operator code is required")
        @Size(max = 20, message = "an operator code is at most 20 characters")
        String operatorCode,

        @Size(max = 45, message = "a contact number is at most 45 characters")
        String contactNum,

        @Size(max = 45, message = "a name is at most 45 characters")
        String name,

        @Size(max = 45, message = "a WhatsApp number is at most 45 characters")
        String whatsappNum) {
}
