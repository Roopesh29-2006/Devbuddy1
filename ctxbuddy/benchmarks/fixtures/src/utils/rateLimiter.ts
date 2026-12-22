/**
 * In-memory token-bucket rate limiter for API gateway throttling.
 */

export interface RateLimitConfig {
  capacity: number;
  refillPerSec: number;
  idleTtlMs: number;
}

export interface RateLimitDecision {
  allowed: boolean;
  remainingTokens: number;
  retryAfterMs: number;
}

interface BucketState {
  tokens: number;
  lastRefillMs: number;
  lastSeenMs: number;
}

/**
 * Computes milliseconds until at least `neededTokens` are available in the bucket.
 */
export function computeRetryAfterMs(
  missingTokens: number,
  refillPerSec: number
): number {
  if (missingTokens <= 0) return 0;
  if (refillPerSec <= 0) return 60_000;
  return Math.ceil((missingTokens / refillPerSec) * 1000);
}

/**
 * Token-bucket rate limiter supporting per-key burst capacity and steady refill.
 */
export class TokenBucketLimiter {
  private readonly buckets = new Map<string, BucketState>();
  private readonly config: RateLimitConfig;

  constructor(config: RateLimitConfig) {
    this.config = config;
  }

  /**
   * Attempts to consume `cost` tokens for `key` at timestamp `nowMs`.
   */
  consume(key: string, cost = 1, nowMs = Date.now()): RateLimitDecision {
    const existing = this.buckets.get(key) ?? {
      tokens: this.config.capacity,
      lastRefillMs: nowMs,
      lastSeenMs: nowMs,
    };

    const elapsedSec = Math.max(0, (nowMs - existing.lastRefillMs) / 1000);
    const replenished = Math.min(
      this.config.capacity,
      existing.tokens + elapsedSec * this.config.refillPerSec
    );

    if (replenished >= cost) {
      const remaining = replenished - cost;
      this.buckets.set(key, {
        tokens: remaining,
        lastRefillMs: nowMs,
        lastSeenMs: nowMs,
      });
      return {
        allowed: true,
        remainingTokens: Math.floor(remaining),
        retryAfterMs: 0,
      };
    }

    const deficit = cost - replenished;
    this.buckets.set(key, {
      tokens: replenished,
      lastRefillMs: nowMs,
      lastSeenMs: nowMs,
    });
    return {
      allowed: false,
      remainingTokens: 0,
      retryAfterMs: computeRetryAfterMs(deficit, this.config.refillPerSec),
    };
  }

  /**
   * Removes idle buckets older than configured `idleTtlMs` to bound memory growth.
   */
  pruneExpiredBuckets(nowMs = Date.now()): number {
    let removed = 0;
    for (const [key, state] of this.buckets.entries()) {
      if (nowMs - state.lastSeenMs > this.config.idleTtlMs) {
        this.buckets.delete(key);
        removed++;
      }
    }
    return removed;
  }
}
