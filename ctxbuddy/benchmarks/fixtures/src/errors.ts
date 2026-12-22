/**
 * Domain error hierarchy and HTTP error response formatting.
 */

export interface SerializedErrorBody {
  code: string;
  message: string;
  statusCode: number;
  requestId?: string;
  details?: Record<string, unknown>;
}

/**
 * Base application error carrying HTTP status code and machine-readable code.
 */
export class AppError extends Error {
  readonly code: string;
  readonly statusCode: number;
  readonly details?: Record<string, unknown>;

  constructor(
    code: string,
    message: string,
    statusCode = 500,
    details?: Record<string, unknown>
  ) {
    super(message);
    this.name = "AppError";
    this.code = code;
    this.statusCode = statusCode;
    this.details = details;
  }

  toJSON(requestId?: string): SerializedErrorBody {
    return {
      code: this.code,
      message: this.message,
      statusCode: this.statusCode,
      requestId,
      details: this.details,
    };
  }
}

export class AuthenticationError extends AppError {
  constructor(message = "Invalid or expired credentials") {
    super("AUTH_INVALID", message, 401);
    this.name = "AuthenticationError";
  }
}

export class AuthorizationError extends AppError {
  constructor(requiredScope: string) {
    super("AUTH_FORBIDDEN", `Missing required scope: ${requiredScope}`, 403, {
      requiredScope,
    });
    this.name = "AuthorizationError";
  }
}

export class InsufficientFundsError extends AppError {
  constructor(orderId: string, requestedCents: number, availableCents: number) {
    super(
      "BILLING_INSUFFICIENT_FUNDS",
      `Insufficient funds for order ${orderId}`,
      402,
      { orderId, requestedCents, availableCents }
    );
    this.name = "InsufficientFundsError";
  }
}

export class OrderStateError extends AppError {
  constructor(orderId: string, fromStatus: string, toStatus: string) {
    super(
      "ORDER_INVALID_TRANSITION",
      `Cannot transition order ${orderId} from ${fromStatus} to ${toStatus}`,
      409,
      { orderId, fromStatus, toStatus }
    );
    this.name = "OrderStateError";
  }
}

export class WebhookSignatureError extends AppError {
  constructor(reason: string) {
    super("WEBHOOK_SIGNATURE_INVALID", reason, 400);
    this.name = "WebhookSignatureError";
  }
}

export class RateLimitExceededError extends AppError {
  readonly retryAfterMs: number;

  constructor(key: string, retryAfterMs: number) {
    super("RATE_LIMIT_EXCEEDED", `Rate limit exceeded for ${key}`, 429, {
      key,
      retryAfterMs,
    });
    this.name = "RateLimitExceededError";
    this.retryAfterMs = retryAfterMs;
  }
}

/**
 * Normalizes unknown thrown values into a deterministic HTTP error envelope.
 */
export function formatErrorResponse(
  error: unknown,
  requestId?: string
): SerializedErrorBody {
  if (error instanceof AppError) {
    return error.toJSON(requestId);
  }
  const message =
    error instanceof Error ? error.message : "Unexpected internal server error";
  return {
    code: "INTERNAL_ERROR",
    message,
    statusCode: 500,
    requestId,
  };
}
