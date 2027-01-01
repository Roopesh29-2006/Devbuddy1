/**
 * What one chat already shows, as hashes of its lines; the text itself is never stored.
 * A helper agent has a chat of its own. After /compact or /clear the old text is gone, so the
 * memory starts again.
 */
import fs from "node:fs/promises";
import path from "node:path";
import { lineKeys } from "@ctx-compile/compiler/repeats";
import { storeDir } from "./store.js";

/** Claude Code clears old results from a long chat, so older text no longer counts as shown. */
export const REMEMBERED_CHARS = 300_000;
const KEPT_MS = 3 * 86_400_000;

export class ChatMemory {
  private outputs: Array<{ chars: number; keys: string[] }> = [];
  private counts = new Map<string, number>();
  private labels = new Map<string, string>();
  private chars = 0;
  /** Calls whose answer was shortened: when Claude asks again, it needs all of it. */
  private shortened = new Set<string>();

  has(key: string): boolean {
    return this.counts.has(key);
  }

  /** The latest call that showed this line. */
  where(key: string): string | undefined {
    return this.labels.get(key) || undefined;
  }

  add(chars: number, keys: string[], label = ""): void {
    this.outputs.push({ chars, keys });
    this.chars += chars;
    for (const k of keys) {
      this.counts.set(k, (this.counts.get(k) ?? 0) + 1);
      this.labels.set(k, label);
    }
    while (this.chars > REMEMBERED_CHARS && this.outputs.length > 1) {
      const old = this.outputs.shift()!;
      this.chars -= old.chars;
      for (const k of old.keys) {
        const n = this.counts.get(k)! - 1;
        if (n > 0) this.counts.set(k, n);
        else {
          this.counts.delete(k);
          this.labels.delete(k);
        }
      }
    }
  }

  markShortened(call: string): void {
    this.shortened.add(call);
  }

  /** True once for each shortened call. */
  askedAgain(call: string): boolean {
    return this.shortened.delete(call);
  }

  clear(): void {
    this.outputs = [];
    this.counts.clear();
    this.labels.clear();
    this.chars = 0;
    this.shortened.clear();
  }
}

const memoryDir = () => path.join(storeDir(), "shown");
const safe = (id: string) => id.replace(/[^\w-]/g, "").slice(0, 80);

function memoryFile(session: string, agent?: string): string {
  return path.join(memoryDir(), `${safe(session)}${agent ? `.${safe(agent)}` : ""}.txt`);
}

export async function loadMemory(session: string, agent?: string): Promise<ChatMemory> {
  const memory = new ChatMemory();
  const text = await fs.readFile(memoryFile(session, agent), "utf-8").catch(() => "");
  for (const line of text.split("\n")) {
    if (line.startsWith("!")) memory.markShortened(line.slice(1));
    else if (line.startsWith("?")) memory.askedAgain(line.slice(1));
    else if (line) {
      const [chars, label, ...keys] = line.split(" ");
      memory.add(Number(chars) || 0, keys, decodeURIComponent(label));
    }
  }
  return memory;
}

/** Appended in one write, so that two commands at the same time do not lose each other's lines. */
export async function saveShown(
  session: string,
  agent: string | undefined,
  entry: { shown: string; label: string; shortened?: string; asked?: string }
): Promise<void> {
  await fs.mkdir(memoryDir(), { recursive: true, mode: 0o700 });
  const lines = [
    ...(entry.asked ? [`?${entry.asked}`] : []),
    ...(entry.shortened ? [`!${entry.shortened}`] : []),
    [entry.shown.length, encodeURIComponent(entry.label), ...lineKeys(entry.shown)].join(" "),
  ];
  await fs.appendFile(memoryFile(session, agent), `${lines.join("\n")}\n`, { encoding: "utf-8", mode: 0o600 });
}

/** The text of this chat is gone from Claude's view. Old files of other chats go as well. */
export async function forgetChat(session: string): Promise<void> {
  await fs.rm(memoryFile(session), { force: true });
  const before = Date.now() - KEPT_MS;
  for (const name of await fs.readdir(memoryDir()).catch(() => [] as string[])) {
    const file = path.join(memoryDir(), name);
    if (((await fs.stat(file).catch(() => null))?.mtimeMs ?? Infinity) < before) await fs.rm(file, { force: true });
  }
}
