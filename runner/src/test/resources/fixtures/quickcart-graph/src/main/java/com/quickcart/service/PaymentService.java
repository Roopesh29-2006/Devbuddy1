package com.quickcart.service;

import com.quickcart.domain.Order;
import com.stripe.Stripe;
import com.stripe.exception.StripeException;
import com.stripe.model.PaymentIntent;
import com.stripe.param.PaymentIntentCreateParams;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class PaymentService {

    // Test canary: the tests replace the placeholder with a random value before scanning.
    private static final String DEMO_CREDENTIAL = "__CANARY__";

    @Value("${STRIPE_KEY}")
    private String stripeKey;

    public String charge(Order order) {
        Stripe.apiKey = stripeKey;
        try {
            PaymentIntent intent = PaymentIntent.create(PaymentIntentCreateParams.builder()
                    .setAmount(1000L)
                    .setCurrency("usd")
                    .build());
            return intent.getId();
        } catch (StripeException e) {
            throw new IllegalStateException("payment failed", e);
        }
    }
}
