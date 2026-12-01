package com.mangle.retailshopapp.apierror;

/** 404 — no TV connection with that box number. */
public class TvConnectionNotFound extends RechargeNotFoundException {

    public TvConnectionNotFound(String dishtvNo) {
        super(ErrorCode.TV_CONNECTION_NOT_FOUND, "No TV connection " + dishtvNo + ".");
    }
}
