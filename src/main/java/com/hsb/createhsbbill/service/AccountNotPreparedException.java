package com.hsb.createhsbbill.service;

/** Thrown when asked to regenerate one account's bill, but that account has no existing bill to regenerate. */
public class AccountNotPreparedException extends RuntimeException {

    public AccountNotPreparedException(String areaCode, int billCycle, String accNbr) {
        super("Account " + accNbr + " has no existing bill for area " + areaCode + ", cycle " + billCycle
                + " - it must be prepared as part of the whole area first.");
    }
}
