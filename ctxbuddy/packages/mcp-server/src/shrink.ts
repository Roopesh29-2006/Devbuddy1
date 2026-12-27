import { compressOutput } from "@ctx-compile/compiler/output";
import { forgetChat, loadMemory, saveShown } from "./chatMemory.js";
import { ownFilters } from "./filters.js";
import { recordSavingLater, saveRawOutput } from "./store.js";
import { callKey, callLabel, tidyFile, tidyText } from "./tidyResult.js";

export { forgetChat };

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

/** One finished tool call, as the hook gets it. */
export interface Finished {
  tool: string;
  input: Record<string, unknown>;
  cwd: string;
  session?: string;
  /** Set inside a helper agent, which does not see what the main chat shows. */
  agent?: string;
}

/** Shorter text for the answer of a tool, or null to leave it as it is. Remembers what Claude reads. */
export async function shrinkResult(call: Finished, raw: string): Promise<string | null> {
  const { tool, input, cwd, session, agent } = call;
  const memory = session ? await loadMemory(session, agent).catch(() => null) : null;
  const key = callKey(tool, input);
  const result = tidyText(tool, input, raw, memory, await ownFilters(cwd).catch(() => []));
  let text = result.text;
  if (!result.complete) {
    const note = `[ctx-compile: shortened; full output in ${await saveRawOutput(raw)}]`;
    text = `${text}\n${note}`;
  }
  const shorter = result.kind !== null && text.length < raw.length;
  const shown = shorter ? text : raw;
  if (session) {
    // A long command often writes a file, and Claude has just written that text itself.
    const typed = typeof input.command === "string" && input.command.length > 600 ? `${input.command}\n` : "";
    await saveShown(session, agent, { shown: typed + shown, label: callLabel(tool, input), ...(result.folded && shorter ? { shortened: key } : { asked: key }) }).catch(() => undefined);
  }
  if (!shorter) return null;
  await recordSavingLater({ at: new Date().toISOString(), cwd, kind: result.kind as string, before: raw, after: text });
  return text;
}

interface ReadFile {
  filePath: string;
  content: string;
  startLine: number;
  numLines: number;
}

/** The same for a file that Claude opened: only lines at its start and end can go, so line numbers stay right. */
export async function shrinkFile(call: Finished, file: ReadFile): Promise<{ file: ReadFile; note: string } | null> {
  const { session, agent, cwd } = call;
  if (!session) return null;
  const memory = await loadMemory(session, agent).catch(() => null);
  if (!memory) return null;
  const key = callKey("Read", { file_path: file.filePath });
  const part = tidyFile(file.filePath, file.content, file.startLine, memory);
  await saveShown(session, agent, { shown: part?.content ?? file.content, label: callLabel("Read", { file_path: file.filePath }), ...(part ? { shortened: key } : { asked: key }) }).catch(() => undefined);
  if (!part) return null;
  const { note, ...rest } = part;
  await recordSavingLater({ at: new Date().toISOString(), cwd, kind: "file", before: file.content, after: `${part.content}\n${note}` });
  return { file: { ...file, ...rest }, note };
}
