package com.quickcart.demo;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;

/** A placed order (named PurchaseOrder because ORDER is an SQL keyword). */
@Entity
public class PurchaseOrder {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long cartId;
    private int itemCount;
    private long totalCents;

    protected PurchaseOrder() {}

    public PurchaseOrder(Long cartId, int itemCount, long totalCents) {
        this.cartId = cartId;
        this.itemCount = itemCount;
        this.totalCents = totalCents;
    }

    public Long getId() { return id; }
    public Long getCartId() { return cartId; }
    public int getItemCount() { return itemCount; }
    public long getTotalCents() { return totalCents; }
}
