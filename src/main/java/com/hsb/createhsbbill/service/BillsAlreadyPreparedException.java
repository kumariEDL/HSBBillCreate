package com.hsb.createhsbbill.service;

/** Thrown when bills already exist for an area + cycle and the caller did not ask to overwrite them. */
public class BillsAlreadyPreparedException extends RuntimeException {

    public BillsAlreadyPreparedException(String areaCode, int billCycle) {
        super("Bills are already prepared for area " + areaCode + ", cycle " + billCycle
                + ". Pass overwrite=true to delete the existing data and prepare it again.");
    }
}
