package com.quickcart.demo;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class CheckoutService {
    private final CartRepository carts;
    private final CartItemRepository cartItems;
    private final PurchaseOrderRepository orders;

    public CheckoutService(CartRepository carts, CartItemRepository cartItems, PurchaseOrderRepository orders) {
        this.carts = carts;
        this.cartItems = cartItems;
        this.orders = orders;
    }

    /** Totals the cart and writes an order. Returns null when the cart does not exist. */
    @Transactional
    public CheckoutResult checkout(Long cartId) {
        if (!carts.existsById(cartId)) return null;
        List<Long> ids = cartItems.findIdsByCartId(cartId);
        long total = 0;
        // All the cart's items in one query (it was one database round trip per item).
        List<CartItem> items = cartItems.findAllById(ids);
        if (items.size() != ids.size()) throw new java.util.NoSuchElementException("a cart item is missing");
        for (CartItem item : items) {
            total += item.getUnitPriceCents() * item.getQuantity();
        }
        PurchaseOrder order = orders.save(new PurchaseOrder(cartId, ids.size(), total));
        return new CheckoutResult(order.getId(), cartId, ids.size(), total);
    }
}
