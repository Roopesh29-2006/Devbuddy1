package com.quickcart.demo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

public interface CartItemRepository extends JpaRepository<CartItem, Long> {
    @Query("select i.id from CartItem i where i.cartId = :cartId order by i.id")
    List<Long> findIdsByCartId(Long cartId);
}
