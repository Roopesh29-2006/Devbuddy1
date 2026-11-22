package com.cases;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/cases")
public class CasesController {

    private final CheckoutService checkout;
    private final Finder finder;
    private final CycleA cycle;

    public CasesController(CheckoutService checkout, Finder finder, CycleA cycle) {
        this.checkout = checkout;
        this.finder = finder;
        this.cycle = cycle;
    }

    @PostMapping("/pay")
    public void pay() {
        checkout.pay(500L);
    }

    @GetMapping("/lookup")
    public Object lookup() {
        return finder.find(42L);
    }

    @GetMapping("/var")
    public Object viaVar() {
        var f = finder;
        return f.find("x");
    }

    @GetMapping("/cycle")
    public void cycle() {
        cycle.a(3);
    }
}
