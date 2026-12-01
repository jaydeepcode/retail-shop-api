package com.mangle.retailshopapp.recharge.model.request;

import jakarta.validation.constraints.Size;

/**
 * Retire a TV connection. The reason is optional free text, no enum (§20.13)
 * — same shape as {@link MarkFailedRequest}'s reason.
 */
public record RetireTvConnectionRequest(

        @Size(max = 255, message = "a reason is at most 255 characters")
        String reason) {
}
