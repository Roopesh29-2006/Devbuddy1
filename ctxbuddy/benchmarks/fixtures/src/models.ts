/**
 * Core domain models and shared types for the CommercePay microservice.
 */

export type CurrencyCode = "USD" | "EUR" | "GBP" | "JPY";

export enum OrderStatus {
  Draft = "draft",
  PendingPayment = "pending_payment",
  Paid = "paid",
  Fulfilled = "fulfilled",
  PartiallyRefunded = "partially_refunded",
  Refunded = "refunded",
  Cancelled = "cancelled",
}

export enum UserRole {
  Customer = "customer",
  Support = "support",
  Finance = "finance",
  Admin = "admin",
}

export interface User {
  id: string;
  tenantId: string;
  email: string;
  passwordHash: string;
  role: UserRole;
  scopes: string[];
  active: boolean;
  createdAt: string;
}

export interface OrderItem {
  sku: string;
  title: string;
  quantity: number;
  unitAmountCents: number;
  taxRateBps: number;
}

export interface Order {
  id: string;
  tenantId: string;
  customerId: string;
  currency: CurrencyCode;
  items: OrderItem[];
  subtotalCents: number;
  taxCents: number;
  totalCents: number;
  refundedCents: number;
  status: OrderStatus;
  paymentIntentId?: string;
  createdAt: string;
  updatedAt: string;
}

export interface Subscription {
  id: string;
  tenantId: string;
  customerId: string;
  planId: string;
  currency: CurrencyCode;
  monthlyAmountCents: number;
  seats: number;
  periodStartMs: number;
  periodEndMs: number;
  active: boolean;
}

export interface PaymentIntent {
  id: string;
  orderId: string;
  customerId: string;
  currency: CurrencyCode;
  amountCents: number;
  capturedCents: number;
  refundedCents: number;
  status: "requires_capture" | "succeeded" | "failed" | "refunded";
  idempotencyKey: string;
}

export interface Invoice {
  id: string;
  subscriptionId: string;
  orderId?: string;
  currency: CurrencyCode;
  amountDueCents: number;
  amountPaidCents: number;
  status: "open" | "paid" | "void" | "uncollectible";
  issuedAt: string;
}

export interface WebhookEvent {
  id: string;
  type: "payment_intent.succeeded" | "charge.refunded" | "invoice.paid";
  createdEpochSec: number;
  payload: Record<string, unknown>;
}

export interface AuditEntry {
  id: string;
  tenantId: string;
  actorId: string;
  action: string;
  resourceId: string;
  timestamp: string;
  metadata: Record<string, unknown>;
}

export const SUPPORTED_CURRENCIES: ReadonlySet<CurrencyCode> = new Set([
  "USD",
  "EUR",
  "GBP",
  "JPY",
]);

/**
 * Type guard verifying a string is a supported ISO currency code.
 */
export function isSupportedCurrency(code: string): code is CurrencyCode {
  return SUPPORTED_CURRENCIES.has(code as CurrencyCode);
}
