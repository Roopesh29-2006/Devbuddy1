import fs from "node:fs";
import path from "node:path";
import { storeDir } from "./store.js";

/** US dollars per million tokens. */
export interface Price {
  input: number;
  output: number;
  cacheRead: number;
  /** A second price list for prompts longer than this many tokens. */
  long?: { over: number; input: number; output: number; cacheRead: number };
}

/** Anthropic API list prices, December 2026. `~/.ctx-compile/prices.json` adds to or replaces them. */
export const PRICES_AS_OF = "2026-12";
const DEFAULT_PRICES: Record<string, Price> = {
  "claude-fable-5-2": { input: 8, output: 40, cacheRead: 0.2 },
  "claude-fable-5-1": { input: 10, output: 50, cacheRead: 0.25 },
  "claude-fable-5": { input: 10, output: 50, cacheRead: 1 },
  "claude-opus-5-6": { input: 4, output: 20, cacheRead: 0.2 },
  "claude-opus-5-5": { input: 4, output: 20, cacheRead: 0.2 },
  "claude-opus-5": { input: 5, output: 25, cacheRead: 0.5 },
  "claude-opus-4-8": { input: 5, output: 25, cacheRead: 0.5 },
  "claude-opus-4-7": { input: 5, output: 25, cacheRead: 0.5 },
  "claude-opus-4-6": { input: 5, output: 25, cacheRead: 0.5 },
  "claude-opus-4-5": { input: 5, output: 25, cacheRead: 0.5 },
  "claude-sonnet-5-6": { input: 2, output: 10, cacheRead: 0.1 },
  "claude-sonnet-5-5": { input: 2, output: 10, cacheRead: 0.1 },
  "claude-sonnet-5": { input: 2, output: 10, cacheRead: 0.2 },
  "claude-sonnet-4-6": { input: 3, output: 15, cacheRead: 0.3 },
  "claude-sonnet-4-5": { input: 3, output: 15, cacheRead: 0.3 },
  "claude-haiku-5-5": {
    input: 0.1,
    output: 0.5,
    cacheRead: 0.01,
    long: { over: 100_000, input: 0.5, output: 2.5, cacheRead: 0.05 },
  },
  "claude-haiku-4-5": { input: 1, output: 5, cacheRead: 0.1 },
};

const CACHE_WRITE_5M = 1.25;
const CACHE_WRITE_1H = 2;
const FAST_MODE = 2;

export interface Usage {
  input_tokens?: number;
  output_tokens?: number;
  cache_read_input_tokens?: number;
  cache_creation_input_tokens?: number;
  cache_creation?: { ephemeral_5m_input_tokens?: number; ephemeral_1h_input_tokens?: number };
  speed?: string;
}

export const pricesFile = () => path.join(storeDir(), "prices.json");

export function loadPrices(file = pricesFile()): Record<string, Price> {
  let own: Record<string, Price>;
  try {
    own = JSON.parse(fs.readFileSync(file, "utf-8"));
  } catch (e) {
    if ((e as NodeJS.ErrnoException).code === "ENOENT") return DEFAULT_PRICES;
    throw new Error(`${file} is not valid JSON: ${(e as Error).message}`);
  }
  for (const [model, p] of Object.entries(own)) {
    if (![p?.input, p?.output, p?.cacheRead].every((v) => typeof v === "number" && v >= 0)) {
      throw new Error(`${file}: "${model}" needs the numbers input, output and cacheRead (dollars per million tokens)`);
    }
  }
  return { ...DEFAULT_PRICES, ...own };
}

/** What one request costs at API list prices, or null when the model's price is not known. */
export function requestCost(model: string, u: Usage, prices: Record<string, Price>): number | null {
  const listed = prices[model] ?? prices[model.replace(/-\d{8}$/, "").replace(/\[.*\]$/, "")];
  if (!listed) return null;
  const fresh = u.input_tokens ?? 0;
  const read = u.cache_read_input_tokens ?? 0;
  const written = u.cache_creation_input_tokens ?? 0;
  const hour = Math.min(written, u.cache_creation?.ephemeral_1h_input_tokens ?? 0);
  const p = listed.long && fresh + read + written > listed.long.over ? listed.long : listed;
  const dollars =
    (fresh * p.input +
      (written - hour) * p.input * CACHE_WRITE_5M +
      hour * p.input * CACHE_WRITE_1H +
      read * p.cacheRead +
      (u.output_tokens ?? 0) * p.output) /
    1e6;
  return u.speed === "fast" ? dollars * FAST_MODE : dollars;
}
