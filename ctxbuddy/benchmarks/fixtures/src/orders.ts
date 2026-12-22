import crypto from "node:crypto";
import { BillingService } from "./billing.js";
import { AppError, OrderStateError } from "./errors.js";
import {
  isSupportedCurrency,
  OrderStatus,
  type CurrencyCode,
  type Order,
  type OrderItem,
} from "./models.js";

const ALLOWED_TRANSITIONS: Record<OrderStatus, OrderStatus[]> = {
  [OrderStatus.Draft]: [OrderStatus.PendingPayment, OrderStatus.Cancelled],
  [OrderStatus.PendingPayment]: [OrderStatus.Paid, OrderStatus.Cancelled],
  [OrderStatus.Paid]: [
    OrderStatus.Fulfilled,
    OrderStatus.PartiallyRefunded,
    OrderStatus.Refunded,
  ],
  [OrderStatus.Fulfilled]: [
    OrderStatus.PartiallyRefunded,
    OrderStatus.Refunded,
  ],
  [OrderStatus.PartiallyRefunded]: [
    OrderStatus.PartiallyRefunded,
    OrderStatus.Refunded,
  ],
  [OrderStatus.Refunded]: [],
  [OrderStatus.Cancelled]: [],
};

/**
 * Computes deterministic subtotal, line-level tax, and grand total in cents.
 */
export function computeOrderTotals(items: OrderItem[]): {
  subtotalCents: number;
  taxCents: number;
  totalCents: number;
} {
  let subtotalCents = 0;
  let taxCents = 0;
  for (const item of items) {
    if (item.quantity <= 0 || item.unitAmountCents < 0) {
      throw new AppError("ORDER_INVALID_LINE", `Invalid line item ${item.sku}`, 400);
    }
    const lineSubtotal = item.quantity * item.unitAmountCents;
    const lineTax = Math.round((lineSubtotal * item.taxRateBps) / 10_000);
    subtotalCents += lineSubtotal;
    taxCents += lineTax;
  }
  return {
    subtotalCents,
    taxCents,
    totalCents: subtotalCents + taxCents,
  };
}

/**
 * Validates whether an order can legally transition from its current status to nextStatus.
 */
export function validateOrderTransition(
  orderId: string,
  current: OrderStatus,
  next: OrderStatus
): void {
  const allowed = ALLOWED_TRANSITIONS[current] ?? [];
  if (!allowed.includes(next)) {
    throw new OrderStateError(orderId, current, next);
  }
}

/**
 * Order lifecycle orchestrator bridging checkout totals, billing charges, and fulfillment.
 */
export class OrderService {
  private readonly orders = new Map<string, Order>();
  private readonly billing: BillingService;

  constructor(billing: BillingService) {
    this.billing = billing;
  }

  /**
   * Creates an order, computes totals, charges the customer, and marks it Paid.
   */
  createCheckoutOrder(
    tenantId: string,
    customerId: string,
    currency: CurrencyCode,
    items: OrderItem[],
    idempotencyKey: string
  ): Order {
    if (!isSupportedCurrency(currency)) {
      throw new AppError("ORDER_UNSUPPORTED_CURRENCY", `Unsupported currency: ${currency}`, 400);
    }
    if (items.length === 0) {
      throw new AppError("ORDER_EMPTY", "Order must include at least one item", 400);
    }

    const totals = computeOrderTotals(items);
    const now = new Date().toISOString();
    const order: Order = {
      id: `ord_${crypto.randomBytes(6).toString("hex")}`,
      tenantId,
      customerId,
      currency,
      items,
      ...totals,
      refundedCents: 0,
      status: OrderStatus.PendingPayment,
      createdAt: now,
      updatedAt: now,
    };

    const intent = this.billing.chargePaymentIntent(
      order.id,
      customerId,
      order.totalCents,
      currency,
      idempotencyKey
    );

    validateOrderTransition(order.id, order.status, OrderStatus.Paid);
    order.paymentIntentId = intent.id;
    order.status = OrderStatus.Paid;
    order.updatedAt = new Date().toISOString();

    this.orders.set(order.id, order);
    return order;
  }

  /**
   * Marks a paid order as fulfilled after warehouse dispatch or digital delivery.
   */
  fulfillOrder(orderId: string): Order {
    const order = this.requireOrder(orderId);
    validateOrderTransition(order.id, order.status, OrderStatus.Fulfilled);
    order.status = OrderStatus.Fulfilled;
    order.updatedAt = new Date().toISOString();
    return order;
  }

  /**
   * Cancels or refunds an order (full or partial) and cascades the refund to BillingService.
   */
  cancelOrderWithRefund(orderId: string, partialCents?: number): Order {
    const order = this.requireOrder(orderId);
    if (!order.paymentIntentId) {
      validateOrderTransition(order.id, order.status, OrderStatus.Cancelled);
      order.status = OrderStatus.Cancelled;
      order.updatedAt = new Date().toISOString();
      return order;
    }

    const receipt = this.billing.issueRefund(order.paymentIntentId, partialCents);
    order.refundedCents += receipt.amountCents;

    const nextStatus =
      order.refundedCents >= order.totalCents
        ? OrderStatus.Refunded
        : OrderStatus.PartiallyRefunded;

    validateOrderTransition(order.id, order.status, nextStatus);
    order.status = nextStatus;
    order.updatedAt = new Date().toISOString();
    return order;
  }

  getOrder(orderId: string): Order | undefined {
    return this.orders.get(orderId);
  }

  private requireOrder(orderId: string): Order {
    const order = this.orders.get(orderId);
    if (!order) {
      throw new AppError("ORDER_NOT_FOUND", `Order ${orderId} not found`, 404);
    }
    return order;
  }
}
