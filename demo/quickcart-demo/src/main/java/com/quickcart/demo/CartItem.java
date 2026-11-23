package com.quickcart.demo;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

/** One line of a cart. Keeps the price from when it was added, so checkout needs no product lookup. */
@Entity
@Table(indexes = @Index(columnList = "cartId"))
public class CartItem {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long cartId;
    private Long productId;
    private int quantity;
    private long unitPriceCents;

    protected CartItem() {}

    public CartItem(Long cartId, Long productId, int quantity, long unitPriceCents) {
        this.cartId = cartId;
        this.productId = productId;
        this.quantity = quantity;
        this.unitPriceCents = unitPriceCents;
    }

    public Long getId() { return id; }
    public Long getCartId() { return cartId; }
    public Long getProductId() { return productId; }
    public int getQuantity() { return quantity; }
    public long getUnitPriceCents() { return unitPriceCents; }
}
