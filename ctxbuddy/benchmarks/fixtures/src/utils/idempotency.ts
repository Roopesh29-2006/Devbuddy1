import crypto from "node:crypto";

/**
 * Idempotency key cache preventing duplicate payment mutations across retries.
 */

export interface IdempotencyRecord {
  key: string;
  requestHash: string;
  status: "in_flight" | "completed";
  responsePayload?: unknown;
  expiresAtMs: number;
}

export type LockAcquireResult =
  | { state: "acquired" }
  | { state: "in_flight" }
  | { state: "replayed"; payload: unknown }
  | { state: "conflict" };

/**
 * Computes a deterministic SHA-256 fingerprint for an API request payload.
 */
export function computeRequestHash(
  method: string,
  path: string,
  body: unknown
): string {
  const serialized = JSON.stringify({
    method: method.toUpperCase(),
    path,
    body: body ?? null,
  });
  return crypto.createHash("sha256").update(serialized).digest("hex");
}

/**
 * In-memory idempotency store supporting lock acquisition, replay, and TTL eviction.
 */
export class IdempotencyStore {
  private readonly records = new Map<string, IdempotencyRecord>();
  private readonly defaultTtlMs: number;

  constructor(defaultTtlMs = 24 * 60 * 60 * 1000) {
    this.defaultTtlMs = defaultTtlMs;
  }

  /**
   * Acquires an exclusive in-flight lock or replays a previously completed result.
   */
  acquireIdempotencyLock(
    key: string,
    requestHash: string,
    nowMs = Date.now()
  ): LockAcquireResult {
    const existing = this.records.get(key);
    if (existing && existing.expiresAtMs > nowMs) {
      if (existing.requestHash !== requestHash) {
        return { state: "conflict" };
      }
      if (existing.status === "completed") {
        return { state: "replayed", payload: existing.responsePayload };
      }
      return { state: "in_flight" };
    }

    this.records.set(key, {
      key,
      requestHash,
      status: "in_flight",
      expiresAtMs: nowMs + this.defaultTtlMs,
    });
    return { state: "acquired" };
  }

  /**
   * Commits the final response payload for an in-flight idempotency key.
   */
  commitIdempotencyResult(key: string, payload: unknown): void {
    const existing = this.records.get(key);
    if (!existing) return;
    existing.status = "completed";
    existing.responsePayload = payload;
  }

  /**
   * Evicts expired idempotency records to free heap memory.
   */
  evictExpiredKeys(nowMs = Date.now()): number {
    let evicted = 0;
    for (const [key, rec] of this.records.entries()) {
      if (rec.expiresAtMs <= nowMs) {
        this.records.delete(key);
        evicted++;
      }
    }
    return evicted;
  }
}
