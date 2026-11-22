package com.proofix.runner.graph;

/** How sure an edge is. A path is as certain as its weakest edge. */
public enum Certainty {
    CERTAIN, POSSIBLE;

    public static Certainty weakest(Certainty a, Certainty b) {
        return a == POSSIBLE || b == POSSIBLE ? POSSIBLE : CERTAIN;
    }
}
