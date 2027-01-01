package dev.settle.core.api;

/** The failure cannot be shown with this bank, or not by this caller. Maps to 409. */
class ScenarioUnavailableException extends RuntimeException {

    ScenarioUnavailableException(String message) {
        super(message);
    }
}
