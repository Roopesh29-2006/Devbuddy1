package com.quickcart.domain;

public class Order {
    private Long id;
    private long totalCents;

    public Order(OrderRequest request) {
        this.totalCents = request.totalCents();
    }

    public Long getId() {
        return id;
    }
}
