package com.quickcart.domain;

public record OrderRequest(long productId, int quantity, long totalCents) {
}
