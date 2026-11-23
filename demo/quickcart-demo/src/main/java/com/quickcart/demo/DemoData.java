package com.quickcart.demo;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Seeds products and carts on every start (the database is in memory). Fixed seed, so every run has the same data. */
@Component
public class DemoData implements ApplicationRunner {
    private final ProductRepository products;
    private final CartRepository carts;
    private final CartItemRepository cartItems;
    private final int itemsPerCart;
    private final int cartCount;
    private final int productCount;

    public DemoData(ProductRepository products, CartRepository carts, CartItemRepository cartItems,
                    @Value("${demo.items-per-cart:50}") int itemsPerCart,
                    @Value("${demo.carts:20}") int cartCount,
                    @Value("${demo.products:200}") int productCount) {
        if (itemsPerCart < 1 || itemsPerCart > 10_000) throw new IllegalArgumentException("demo.items-per-cart must be 1..10000");
        if (cartCount < 1 || cartCount > 1_000) throw new IllegalArgumentException("demo.carts must be 1..1000");
        if (productCount < 1 || productCount > 10_000) throw new IllegalArgumentException("demo.products must be 1..10000");
        this.products = products;
        this.carts = carts;
        this.cartItems = cartItems;
        this.itemsPerCart = itemsPerCart;
        this.cartCount = cartCount;
        this.productCount = productCount;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        Random random = new Random(42);
        List<Product> created = new ArrayList<>();
        for (int i = 1; i <= productCount; i++) {
            created.add(new Product("Product " + i, 100 + random.nextInt(9_900)));
        }
        List<Product> saved = products.saveAll(created);
        List<CartItem> items = new ArrayList<>();
        for (int c = 1; c <= cartCount; c++) {
            Cart cart = carts.save(new Cart("customer-" + c));
            for (int i = 0; i < itemsPerCart; i++) {
                Product p = saved.get(random.nextInt(saved.size()));
                items.add(new CartItem(cart.getId(), p.getId(), 1 + random.nextInt(3), p.getPriceCents()));
            }
        }
        cartItems.saveAll(items);
        System.out.println("demo data: " + productCount + " products, " + cartCount + " carts with "
                + itemsPerCart + " items each");
    }
}
