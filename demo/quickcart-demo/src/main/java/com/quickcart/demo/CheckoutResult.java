package com.quickcart.demo;

public record CheckoutResult(Long orderId, Long cartId, int items, long totalCents) {}
