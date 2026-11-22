package com.cases;

public class CycleB {

    private final CycleA a;

    public CycleB(CycleA a) {
        this.a = a;
    }

    public void b(int n) {
        a.a(n);
        System.getenv("CYCLE_FLAG");
    }
}
