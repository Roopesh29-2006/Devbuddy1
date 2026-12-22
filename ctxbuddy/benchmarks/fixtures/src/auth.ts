import crypto from "node:crypto";
import { AuthenticationError, AuthorizationError } from "./errors.js";
import { UserRole, type User } from "./models.js";

export interface SessionClaims {
  sub: string;
  tenantId: string;
  role: UserRole;
  scopes: string[];
  iat: number;
  exp: number;
}

export interface ApiKeyRecord {
  keyId: string;
  tenantId: string;
  hash: string;
  scopes: string[];
  revoked: boolean;
  expiresAtMs: number;
}

const ROLE_DEFAULT_SCOPES: Record<UserRole, string[]> = {
  [UserRole.Customer]: ["orders:read", "orders:create"],
  [UserRole.Support]: ["orders:read", "orders:refund", "webhooks:read"],
  [UserRole.Finance]: ["orders:read", "billing:read", "billing:refund", "invoices:write"],
  [UserRole.Admin]: ["orders:*", "billing:*", "webhooks:*", "admin:*"],
};

/**
 * Signs a compact HMAC-SHA256 bearer token for a validated user session.
 */
export function signAccessToken(
  user: User,
  secret: string,
  ttlSec = 3600
): string {
  const nowSec = Math.floor(Date.now() / 1000);
  const claims: SessionClaims = {
    sub: user.id,
    tenantId: user.tenantId,
    role: user.role,
    scopes:
      user.scopes.length > 0 ? user.scopes : ROLE_DEFAULT_SCOPES[user.role],
    iat: nowSec,
    exp: nowSec + ttlSec,
  };
  const payload = Buffer.from(JSON.stringify(claims)).toString("base64url");
  const sig = crypto
    .createHmac("sha256", secret)
    .update(payload)
    .digest("base64url");
  return `${payload}.${sig}`;
}

/**
 * Verifies token signature and expiration timestamp, returning decoded claims.
 */
export function verifyAccessToken(token: string, secret: string): SessionClaims {
  const parts = token.split(".");
  if (parts.length !== 2) {
    throw new AuthenticationError("Malformed access token");
  }
  const [payload, providedSig] = parts;
  const expectedSig = crypto
    .createHmac("sha256", secret)
    .update(payload)
    .digest("base64url");

  const bufA = Buffer.from(providedSig);
  const bufB = Buffer.from(expectedSig);
  if (bufA.length !== bufB.length || !crypto.timingSafeEqual(bufA, bufB)) {
    throw new AuthenticationError("Token signature verification failed");
  }

  const claims = JSON.parse(
    Buffer.from(payload, "base64url").toString("utf-8")
  ) as SessionClaims;

  const nowSec = Math.floor(Date.now() / 1000);
  if (claims.exp <= nowSec) {
    throw new AuthenticationError("Access token expired");
  }
  return claims;
}

/**
 * Checks whether a caller's granted scopes satisfy a required permission string.
 */
export function hasPermission(
  grantedScopes: string[],
  requiredScope: string
): boolean {
  if (grantedScopes.includes(requiredScope)) return true;
  if (grantedScopes.includes("*")) return true;

  const [reqNamespace] = requiredScope.split(":");
  return grantedScopes.some((scope) => scope === `${reqNamespace}:*`);
}

/**
 * Authentication and API-key lifecycle management service.
 */
export class AuthService {
  private readonly secret: string;
  private readonly apiKeys = new Map<string, ApiKeyRecord>();

  constructor(secret: string) {
    this.secret = secret;
  }

  authenticateBearer(headerValue: string | undefined): SessionClaims {
    if (!headerValue || !headerValue.startsWith("Bearer ")) {
      throw new AuthenticationError("Missing Bearer authorization header");
    }
    const rawToken = headerValue.slice("Bearer ".length).trim();
    return verifyAccessToken(rawToken, this.secret);
  }

  assertScope(claims: SessionClaims, requiredScope: string): void {
    if (!hasPermission(claims.scopes, requiredScope)) {
      throw new AuthorizationError(requiredScope);
    }
  }

  rotateApiKey(
    tenantId: string,
    previousKeyId: string | null,
    scopes: string[],
    ttlMs = 30 * 24 * 3600 * 1000
  ): { keyId: string; plainSecret: string } {
    if (previousKeyId) {
      const existing = this.apiKeys.get(previousKeyId);
      if (existing && existing.tenantId === tenantId) {
        existing.revoked = true;
      }
    }

    const keyId = `key_${crypto.randomBytes(6).toString("hex")}`;
    const plainSecret = `cp_live_${crypto.randomBytes(20).toString("hex")}`;
    const hash = crypto.createHash("sha256").update(plainSecret).digest("hex");

    this.apiKeys.set(keyId, {
      keyId,
      tenantId,
      hash,
      scopes,
      revoked: false,
      expiresAtMs: Date.now() + ttlMs,
    });

    return { keyId, plainSecret };
  }
}
