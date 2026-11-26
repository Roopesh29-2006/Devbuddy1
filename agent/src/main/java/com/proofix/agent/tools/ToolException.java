package com.proofix.agent.tools;

/** A tool refused or failed; the message goes to the model, so it must hold no path, SQL or source text. */
public class ToolException extends Exception {
    public ToolException(String message) {
        super(message);
    }
}
