package dev.settle.core.api;

/** A simulated bank could not be reached to control or inspect it. Maps to 503. */
class BankUnavailableException extends RuntimeException {

    BankUnavailableException(String message) {
        super(message);
    }
}
