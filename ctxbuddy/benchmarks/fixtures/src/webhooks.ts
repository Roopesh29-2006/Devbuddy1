import crypto from "node:crypto";
import { BillingService } from "./billing.js";
import { WebhookSignatureError } from "./errors.js";
import type { WebhookEvent } from "./models.js";
import { OrderService } from "./orders.js";

export interface DeliveryRecord {
  eventId: string;
  type: WebhookEvent["type"];
  processedAtMs: number;
  outcome: "processed" | "duplicate_ignored";
}

const MAX_REPLAY_AGE_SEC = 300;

/**
 * Verifies Stripe-style HMAC-SHA256 webhook signature header and replay window.
 */
export function verifyHmacSignature(
  rawBody: string,
  signatureHeader: string | undefined,
  secret: string,
  nowEpochSec = Math.floor(Date.now() / 1000)
): void {
  if (!signatureHeader) {
    throw new WebhookSignatureError("Missing x-webhook-signature header");
  }

  const fields = Object.fromEntries(
    signatureHeader.split(",").map((pair) => {
      const [k, v] = pair.split("=");
      return [k?.trim(), v?.trim()];
    })
  );

  const timestamp = Number(fields.t);
  const providedSig = fields.v1;
  if (!Number.isFinite(timestamp) || !providedSig) {
    throw new WebhookSignatureError("Malformed signature header format");
  }

  if (Math.abs(nowEpochSec - timestamp) > MAX_REPLAY_AGE_SEC) {
    throw new WebhookSignatureError("Webhook timestamp outside replay tolerance");
  }

  const expectedSig = crypto
    .createHmac("sha256", secret)
    .update(`${timestamp}.${rawBody}`)
    .digest("hex");

  const bufA = Buffer.from(providedSig);
  const bufB = Buffer.from(expectedSig);
  if (bufA.length !== bufB.length || !crypto.timingSafeEqual(bufA, bufB)) {
    throw new WebhookSignatureError("HMAC signature mismatch");
  }
}

/**
 * Dispatches verified payment gateway webhook events to OrderService and BillingService.
 */
export class WebhookProcessor {
  private readonly processedIds = new Set<string>();
  private readonly deliveryLog: DeliveryRecord[] = [];
  private readonly orders: OrderService;
  private readonly billing: BillingService;
  private readonly signingSecret: string;

  constructor(
    orders: OrderService,
    billing: BillingService,
    signingSecret: string
  ) {
    this.orders = orders;
    this.billing = billing;
    this.signingSecret = signingSecret;
  }

  /**
   * Verifies raw webhook payload signature, deduplicates replays, and routes to handlers.
   */
  dispatchWebhookEvent(
    rawBody: string,
    signatureHeader: string | undefined
  ): DeliveryRecord {
    verifyHmacSignature(rawBody, signatureHeader, this.signingSecret);
    const event = JSON.parse(rawBody) as WebhookEvent;

    if (this.processedIds.has(event.id)) {
      return this.recordDeliveryAttempt(event, "duplicate_ignored");
    }

    if (event.type === "payment_intent.succeeded") {
      this.handlePaymentSucceeded(event);
    } else if (event.type === "charge.refunded") {
      this.handleChargeRefunded(event);
    } else if (event.type === "invoice.paid") {
      const invoiceId = String(event.payload.invoiceId ?? "");
      const paidCents = Number(event.payload.amountPaidCents ?? 0);
      this.billing.syncInvoiceStatus(invoiceId, paidCents);
    }

    this.processedIds.add(event.id);
    return this.recordDeliveryAttempt(event, "processed");
  }

  /**
   * Marks the corresponding order as fulfilled upon gateway payment confirmation.
   */
  handlePaymentSucceeded(event: WebhookEvent): void {
    const orderId = String(event.payload.orderId ?? "");
    if (orderId) {
      this.orders.fulfillOrder(orderId);
    }
  }

  /**
   * Propagates external gateway refund notifications into order and billing state.
   */
  handleChargeRefunded(event: WebhookEvent): void {
    const orderId = String(event.payload.orderId ?? "");
    const refundedCents =
      typeof event.payload.amountCents === "number"
        ? event.payload.amountCents
        : undefined;
    if (orderId) {
      this.orders.cancelOrderWithRefund(orderId, refundedCents);
    }
  }

  recordDeliveryAttempt(
    event: WebhookEvent,
    outcome: DeliveryRecord["outcome"]
  ): DeliveryRecord {
    const record: DeliveryRecord = {
      eventId: event.id,
      type: event.type,
      processedAtMs: Date.now(),
      outcome,
    };
    this.deliveryLog.push(record);
    return record;
  }

  getDeliveryLog(): readonly DeliveryRecord[] {
    return this.deliveryLog;
  }
}
