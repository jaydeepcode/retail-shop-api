package com.mangle.retailshopapp.recharge.model.request;

import java.time.LocalDate;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Posts the aggregate correction for a now-superseded rate
 * (next-session-rates-screen.md, backend scope 3 and 4's third endpoint).
 *
 * <p>No field for the amount or the true rate: both are read off the rate
 * table itself ({@code SUPERSEDED_BY} and the successor's {@code RATE_PCT}),
 * never from this request, so the posted figure can never disagree with what
 * the rate table says is now current.
 */
public record RateCorrectionRequest(

        /** The day the true rate was learned — the correcting JOURNAL's own date. */
        @NotNull(message = "an asOfDate is required")
        LocalDate asOfDate,

        @NotBlank(message = "a note is required: why the rate was wrong")
        @Size(max = 255, message = "a note is at most 255 characters")
        String note) {
}
