package com.cases;

public class CycleA {

    private final CycleB b;

    public CycleA(CycleB b) {
        this.b = b;
    }

    public void a(int n) {
        if (n > 0) {
            b.b(n - 1);
        }
    }
}
