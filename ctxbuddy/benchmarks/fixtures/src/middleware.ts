import crypto from "node:crypto";
import { AuthService, hasPermission, type SessionClaims } from "./auth.js";
import {
  AuthorizationError,
  formatErrorResponse,
  type SerializedErrorBody,
} from "./errors.js";
import type { UserRole } from "./models.js";

export interface IncomingRequest {
  method: string;
  path: string;
  headers: Record<string, string | undefined>;
  body?: unknown;
}

export interface RequestContext {
  requestId: string;
  tenantId: string;
  claims?: SessionClaims;
  startedAtMs: number;
}

export interface MiddlewareResponse {
  status: number;
  body: unknown;
  headers: Record<string, string>;
}

/**
 * Ensures every incoming request carries a correlation ID for tracing.
 */
export function attachRequestId(req: IncomingRequest): string {
  const existing = req.headers["x-request-id"];
  if (existing && existing.trim().length > 0) {
    return existing.trim();
  }
  return `req_${crypto.randomBytes(8).toString("hex")}`;
}

/**
 * Authenticates the request using Bearer JWT claims and attaches tenant context.
 */
export function authenticateRequest(
  req: IncomingRequest,
  authService: AuthService
): RequestContext {
  const requestId = attachRequestId(req);
  const claims = authService.authenticateBearer(req.headers["authorization"]);
  return {
    requestId,
    tenantId: claims.tenantId,
    claims,
    startedAtMs: Date.now(),
  };
}

/**
 * Enforces role and permission scope requirements on an authenticated request context.
 */
export function requireRole(
  ctx: RequestContext,
  allowedRoles: UserRole[],
  requiredScope?: string
): void {
  if (!ctx.claims) {
    throw new AuthorizationError(requiredScope ?? "authenticated");
  }
  const roleAllowed = allowedRoles.includes(ctx.claims.role);
  const scopeAllowed = requiredScope
    ? hasPermission(ctx.claims.scopes, requiredScope)
    : true;

  if (!roleAllowed && !scopeAllowed) {
    throw new AuthorizationError(requiredScope ?? allowedRoles.join("|"));
  }
}

/**
 * Verifies tenant isolation so one tenant cannot read or mutate another tenant's records.
 */
export function withTenantContext<T>(
  ctx: RequestContext,
  resourceTenantId: string,
  action: () => T
): T {
  if (ctx.tenantId !== resourceTenantId) {
    throw new AuthorizationError(`tenant:${resourceTenantId}`);
  }
  return action();
}

/**
 * Top-level error boundary converting thrown errors into structured HTTP responses.
 */
export function errorHandlerMiddleware(
  error: unknown,
  ctx?: Partial<RequestContext>
): MiddlewareResponse {
  const payload: SerializedErrorBody = formatErrorResponse(
    error,
    ctx?.requestId
  );
  return {
    status: payload.statusCode,
    body: payload,
    headers: {
      "content-type": "application/json",
      "x-request-id": ctx?.requestId ?? "unknown",
    },
  };
}
