package com.proofix.runner.angio;

/** A refused or failed angiogram step. The message is fixed text plus values the user supplied; never file contents. */
public sealed class AngioException extends Exception permits LoginLostException {
    public AngioException(String message) {
        super(message);
    }
}
