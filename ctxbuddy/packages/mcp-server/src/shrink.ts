import { compressOutput } from "@ctx-compile/compiler/output";
import { ownFilters } from "./filters.js";
import { recordSavingLater, saveRawOutput } from "./store.js";

/**
 * Compressed output, or null when the original should be shown. When something was left out, the
 * original is saved first and the text says where.
 */
export async function shrinkOutput(
  command: string,
  raw: string,
  cwd: string,
  tail?: number
): Promise<string | null> {
  const result = compressOutput(command, raw, await ownFilters(cwd).catch(() => []));
  if (!result.changed || !result.kind) return null;
  // What the reader would have seen without shortening.
  const shown = tail ? raw.trimEnd().split("\n").slice(-tail).join("\n") : raw;
  if (tail && result.text.length >= shown.length) return null;
  const text = result.complete
    ? result.text
    : `${result.text}\n[ctx-compile: shortened; full output in ${await saveRawOutput(raw)}]`;
  if (!result.complete && text.length >= shown.length) return null;
  await recordSavingLater({ at: new Date().toISOString(), cwd, kind: result.kind, before: shown, after: text });
  return text;
}
