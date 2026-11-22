package com.cases;

import com.stripe.model.Charge;

public class StripeGateway implements PaymentGateway {

    @Override
    public void authorize(long cents) {
        Charge.create(java.util.Map.of("amount", cents));
    }
}
