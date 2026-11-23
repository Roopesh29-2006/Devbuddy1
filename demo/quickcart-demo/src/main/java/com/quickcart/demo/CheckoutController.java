package com.quickcart.demo;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class CheckoutController {
    private final CheckoutService checkoutService;

    public CheckoutController(CheckoutService checkoutService) {
        this.checkoutService = checkoutService;
    }

    @PostMapping("/checkout")
    public ResponseEntity<CheckoutResult> checkout(@RequestBody CheckoutRequest request) {
        if (request == null || request.cartId() == null) return ResponseEntity.badRequest().build();
        CheckoutResult result = checkoutService.checkout(request.cartId());
        return result == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(result);
    }
}
