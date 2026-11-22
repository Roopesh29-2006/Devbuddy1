package com.cases;

public interface PaymentGateway {
    void authorize(long cents);
}
