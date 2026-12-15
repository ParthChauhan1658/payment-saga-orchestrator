package com.paymentsaga.wallet;

/** The request is malformed; nothing was written. */
public class InvalidRequestException extends RuntimeException {

    public InvalidRequestException(String message) {
        super(message);
    }
}
