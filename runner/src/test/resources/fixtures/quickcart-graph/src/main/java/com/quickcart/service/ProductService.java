package com.quickcart.service;

import com.quickcart.domain.Product;
import com.quickcart.repository.ProductRepository;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class ProductService {

    private final ProductRepository productRepository;
    private final RedisTemplate<String, List<Product>> cache;

    public ProductService(ProductRepository productRepository, RedisTemplate<String, List<Product>> cache) {
        this.productRepository = productRepository;
        this.cache = cache;
    }

    public List<Product> listProducts() {
        List<Product> cached = cache.opsForValue().get("products");
        if (cached != null) {
            return cached;
        }
        List<Product> products = productRepository.findAll();
        cache.opsForValue().set("products", products);
        return products;
    }
}
