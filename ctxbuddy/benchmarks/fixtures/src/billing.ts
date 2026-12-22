import crypto from "node:crypto";
import { AppError, InsufficientFundsError } from "./errors.js";
import {
  isSupportedCurrency,
  type CurrencyCode,
  type Invoice,
  type PaymentIntent,
  type Subscription,
} from "./models.js";

export interface LedgerEntry {
  id: string;
  accountId: string;
  orderId?: string;
  currency: CurrencyCode;
  deltaCents: number;
  kind: "charge" | "refund" | "proration_credit";
  createdAt: string;
}

export interface RefundReceipt {
  refundId: string;
  paymentIntentId: string;
  amountCents: number;
  currency: CurrencyCode;
  remainingCapturedCents: number;
}

/**
 * Calculates mid-cycle seat upgrade proration in cents.
 */
export function calculateProration(
  subscription: Subscription,
  newMonthlyAmountCents: number,
  effectiveAtMs: number
): number {
  const totalWindow = subscription.periodEndMs - subscription.periodStartMs;
  if (totalWindow <= 0) {
    throw new AppError("BILLING_INVALID_PERIOD", "Invalid billing period", 400);
  }
  const clampedNow = Math.min(
    subscription.periodEndMs,
    Math.max(subscription.periodStartMs, effectiveAtMs)
  );
  const remainingFraction =
    (subscription.periodEndMs - clampedNow) / totalWindow;
  const delta = newMonthlyAmountCents - subscription.monthlyAmountCents;
  return Math.round(delta * remainingFraction);
}

/**
 * Core billing engine managing charges, refunds, invoices, and double-entry ledger records.
 */
export class BillingService {
  private readonly balances = new Map<string, number>();
  private readonly intents = new Map<string, PaymentIntent>();
  private readonly invoices = new Map<string, Invoice>();
  private readonly ledger: LedgerEntry[] = [];

  seedCustomerBalance(customerId: string, balanceCents: number): void {
    this.balances.set(customerId, balanceCents);
  }

  /**
   * Captures funds for an order payment intent and writes a ledger charge entry.
   */
  chargePaymentIntent(
    orderId: string,
    customerId: string,
    amountCents: number,
    currency: CurrencyCode,
    idempotencyKey: string
  ): PaymentIntent {
    if (!isSupportedCurrency(currency)) {
      throw new AppError("BILLING_UNSUPPORTED_CURRENCY", `Unsupported currency ${currency}`, 400);
    }
    if (amountCents <= 0) {
      throw new AppError("BILLING_INVALID_AMOUNT", "Charge amount must be positive", 400);
    }

    const available = this.balances.get(customerId) ?? 0;
    if (available < amountCents) {
      throw new InsufficientFundsError(orderId, amountCents, available);
    }

    this.balances.set(customerId, available - amountCents);
    const intent: PaymentIntent = {
      id: `pi_${crypto.randomBytes(6).toString("hex")}`,
      orderId,
      customerId,
      currency,
      amountCents,
      capturedCents: amountCents,
      refundedCents: 0,
      status: "succeeded",
      idempotencyKey,
    };

    this.intents.set(intent.id, intent);
    this.recordLedger(customerId, orderId, currency, -amountCents, "charge");
    return intent;
  }

  /**
   * Issues a full or partial refund against an already-captured PaymentIntent.
   */
  issueRefund(paymentIntentId: string, requestedCents?: number): RefundReceipt {
    const intent = this.intents.get(paymentIntentId);
    if (!intent) {
      throw new AppError("BILLING_INTENT_NOT_FOUND", `Unknown payment intent ${paymentIntentId}`, 404);
    }

    const refundable = intent.capturedCents - intent.refundedCents;
    const amountCents = requestedCents ?? refundable;
    if (amountCents <= 0 || amountCents > refundable) {
      throw new AppError(
        "BILLING_INVALID_REFUND",
        `Refund ${amountCents} exceeds refundable balance ${refundable}`,
        400
      );
    }

    intent.refundedCents += amountCents;
    if (intent.refundedCents === intent.capturedCents) {
      intent.status = "refunded";
    }

    const currentBalance = this.balances.get(intent.customerId) ?? 0;
    this.balances.set(intent.customerId, currentBalance + amountCents);
    this.recordLedger(
      intent.customerId,
      intent.orderId,
      intent.currency,
      amountCents,
      "refund"
    );

    return {
      refundId: `re_${crypto.randomBytes(6).toString("hex")}`,
      paymentIntentId: intent.id,
      amountCents,
      currency: intent.currency,
      remainingCapturedCents: intent.capturedCents - intent.refundedCents,
    };
  }

  /**
   * Synchronizes invoice payment state after payment confirmation or voiding.
   */
  syncInvoiceStatus(invoiceId: string, paidCents: number): Invoice {
    const invoice = this.invoices.get(invoiceId);
    if (!invoice) {
      throw new AppError("INVOICE_NOT_FOUND", `Invoice ${invoiceId} not found`, 404);
    }
    invoice.amountPaidCents += paidCents;
    if (invoice.amountPaidCents >= invoice.amountDueCents) {
      invoice.status = "paid";
    }
    return invoice;
  }

  registerInvoice(invoice: Invoice): void {
    this.invoices.set(invoice.id, invoice);
  }

  getLedgerEntries(): readonly LedgerEntry[] {
    return this.ledger;
  }

  private recordLedger(
    accountId: string,
    orderId: string | undefined,
    currency: CurrencyCode,
    deltaCents: number,
    kind: LedgerEntry["kind"]
  ): void {
    this.ledger.push({
      id: `led_${crypto.randomBytes(6).toString("hex")}`,
      accountId,
      orderId,
      currency,
      deltaCents,
      kind,
      createdAt: new Date().toISOString(),
    });
  }
}
