package com.proofix.runner.angio;

/** A refused or failed angiogram step. The message is fixed text plus values the user supplied; never file contents. */
public final class AngioException extends Exception {
    public AngioException(String message) {
        super(message);
    }
}
