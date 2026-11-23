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
        // ANGIO-SLOW (N+1): one database round trip per cart item, so a 50-item cart costs
        // 50 separate queries. Fix: load the items in one query, e.g. cartItems.findAllById(ids)
        // or a query by cartId that returns the CartItem rows.
        for (Long id : ids) {
            CartItem item = cartItems.findById(id).orElseThrow();
            total += item.getUnitPriceCents() * item.getQuantity();
        }
        PurchaseOrder order = orders.save(new PurchaseOrder(cartId, ids.size(), total));
        return new CheckoutResult(order.getId(), cartId, ids.size(), total);
    }
}
