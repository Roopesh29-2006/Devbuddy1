package com.proofix.agent.tools;

import java.util.List;

/** The neutral-word check, for tests in other packages (finding texts). */
public final class NeutralWordsTestAccess {
    private NeutralWordsTestAccess() {}

    public static List<String> offenders(String text) {
        return NeutralWordsTest.offenders(text);
    }
}
