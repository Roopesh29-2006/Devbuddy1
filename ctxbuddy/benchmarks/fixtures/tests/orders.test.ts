import crypto from "node:crypto";
import { BillingService } from "../src/billing.js";
import { OrderStatus, type OrderItem, type WebhookEvent } from "../src/models.js";
import { OrderService } from "../src/orders.js";
import { WebhookProcessor } from "../src/webhooks.js";

/**
 * Builds deterministic line items for checkout integration tests.
 */
export function createMockItems(): OrderItem[] {
  return [
    {
      sku: "SKU-PRO-SEAT",
      title: "Pro Workspace Seat",
      quantity: 2,
      unitAmountCents: 2500,
      taxRateBps: 800,
    },
  ];
}

/**
 * Signs a synthetic webhook payload with HMAC-SHA256 for test delivery.
 */
export function signMockWebhook(rawBody: string, secret: string): string {
  const ts = Math.floor(Date.now() / 1000);
  const sig = crypto
    .createHmac("sha256", secret)
    .update(`${ts}.${rawBody}`)
    .digest("hex");
  return `t=${ts},v1=${sig}`;
}

/**
 * Verifies end-to-end checkout, fulfillment, and partial refund cascade.
 */
export function testRefundCascade(): boolean {
  const billing = new BillingService();
  billing.seedCustomerBalance("cust_1", 10_000);
  const orders = new OrderService(billing);

  const order = orders.createCheckoutOrder(
    "tenant_1",
    "cust_1",
    "USD",
    createMockItems(),
    "idem_checkout_1"
  );

  orders.fulfillOrder(order.id);
  const refunded = orders.cancelOrderWithRefund(order.id, 2000);
  return (
    refunded.status === OrderStatus.PartiallyRefunded &&
    refunded.refundedCents === 2000
  );
}

/**
 * Verifies webhook dispatch deduplication ignores replayed events.
 */
export function testWebhookReplayProtection(): boolean {
  const secret = "whsec_test_secret";
  const billing = new BillingService();
  billing.seedCustomerBalance("cust_2", 20_000);
  const orders = new OrderService(billing);
  const processor = new WebhookProcessor(orders, billing, secret);

  const order = orders.createCheckoutOrder(
    "tenant_1",
    "cust_2",
    "USD",
    createMockItems(),
    "idem_checkout_2"
  );

  const event: WebhookEvent = {
    id: "evt_001",
    type: "payment_intent.succeeded",
    createdEpochSec: Math.floor(Date.now() / 1000),
    payload: { orderId: order.id },
  };
  const body = JSON.stringify(event);
  const sig = signMockWebhook(body, secret);

  const first = processor.dispatchWebhookEvent(body, sig);
  const second = processor.dispatchWebhookEvent(body, sig);
  return first.outcome === "processed" && second.outcome === "duplicate_ignored";
}
