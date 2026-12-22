import { getEncoding, type Tiktoken } from "js-tiktoken";

let encoder: Tiktoken | null = null;

/** The encoder splits text into words with this pattern, and no token crosses a word. */
let words: RegExp | null = null;
/** Code repeats the same words, so most of them are looked up instead of encoded again. */
const seen = new Map<string, number>();
const MAX_SEEN = 100_000;

function getEncoder(): Tiktoken {
  if (!encoder) {
    encoder = getEncoding("cl100k_base");
  }
  return encoder;
}

/**
 * Count exact LLM tokens using cl100k_base.
 * Falls back to ~4 chars/token if encoding fails on unusual binary/surrogate input.
 */
export function countTokens(text: string): number {
  if (!text) return 0;
  try {
    const enc = getEncoder();
    words ??= new RegExp((enc as unknown as { patStr: string }).patStr, "gu");
    if (seen.size > MAX_SEEN) seen.clear();
    let total = 0;
    for (const word of text.match(words) ?? []) {
      let n = seen.get(word);
      if (n === undefined) {
        n = enc.encode(word, [], []).length;
        if (word.length <= 64) seen.set(word, n);
      }
      total += n;
    }
    return total;
  } catch {
    return Math.ceil(text.length / 4);
  }
}
