package com.proofix.runner.angio;

/** The app asked a logged-in {@link Visitor} for the login again: the run ended, and its numbers mean nothing. */
public final class LoginLostException extends AngioException {
    public LoginLostException() {
        super("The login was lost");
    }
}
