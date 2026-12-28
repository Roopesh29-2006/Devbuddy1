package com.proofix.agent.security;

/** A scan that did not run or did not finish; the message is safe to show (no scanner output, no secret). */
public final class ScanException extends Exception {
    public ScanException(String message) {
        super(message);
    }
}
