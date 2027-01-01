package dev.settle.core.simulation;

/** A simulated bank could not be reached to control or inspect it. Maps to 503. */
public class BankUnavailableException extends RuntimeException {

    BankUnavailableException(String bank) {
        super(bank + " does not answer. It may be starting; try again in a minute");
    }
}
