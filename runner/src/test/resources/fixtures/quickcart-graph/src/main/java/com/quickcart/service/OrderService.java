package com.quickcart.service;

import com.quickcart.domain.Order;
import com.quickcart.domain.OrderRequest;
import com.quickcart.repository.OrderRepository;
import org.springframework.stereotype.Service;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final PaymentService paymentService;

    public OrderService(OrderRepository orderRepository, PaymentService paymentService) {
        this.orderRepository = orderRepository;
        this.paymentService = paymentService;
    }

    public Order findOrder(Long id) {
        return orderRepository.findById(id).orElseThrow();
    }

    public Order placeOrder(OrderRequest request) {
        Order order = new Order(request);
        Order saved = orderRepository.save(order);
        paymentService.charge(saved);
        return saved;
    }
}
