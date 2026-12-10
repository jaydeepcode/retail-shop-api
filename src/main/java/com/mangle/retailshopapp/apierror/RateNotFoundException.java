package com.mangle.retailshopapp.apierror;

/** 404 — no commission rate with that id. */
public class RateNotFoundException extends RechargeNotFoundException {

    public RateNotFoundException(long rateId) {
        super(ErrorCode.RATE_NOT_FOUND, "No commission rate " + rateId + ".");
    }
}
