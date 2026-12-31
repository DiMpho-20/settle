package dev.settle.core.incoming;

/** The message cannot be an instruction to Settle, so it was not taken in. The bank has to correct it. */
public class InvalidInstructionException extends RuntimeException {

    InvalidInstructionException(String message) {
        super(message);
    }
}
