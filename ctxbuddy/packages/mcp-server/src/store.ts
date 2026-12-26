import { spawn } from "node:child_process";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

/** Full outputs and the savings log stay on this machine, outside the user's repo. */
const KEPT_OUTPUTS = 40;

export interface SavingEntry {
  at: string;
  cwd: string;
  kind: string;
  before: number;
  after: number;
}

export function storeDir(): string {
  return process.env.CTX_COMPILE_HOME ?? path.join(os.homedir(), ".ctx-compile");
}

function savingsFile(): string {
  return path.join(storeDir(), "savings.jsonl");
}

/** Writes a file in one step, so another process never reads half of it. */
export async function writeWhole(file: string, text: string): Promise<void> {
  await fs.mkdir(path.dirname(file), { recursive: true, mode: 0o700 });
  const part = `${file}.${process.pid}.tmp`;
  try {
    await fs.writeFile(part, text, { encoding: "utf-8", mode: 0o600 });
    await fs.rename(part, file);
  } catch (err) {
    await fs.rm(part, { force: true });
    throw err;
  }
}

async function keep(text: string, extension: string): Promise<string> {
  const dir = path.join(storeDir(), "output");
  await fs.mkdir(dir, { recursive: true, mode: 0o700 });
  const file = path.join(dir, `${Date.now().toString(36)}-${process.pid.toString(36)}${extension}`);
  await fs.writeFile(file, text, { encoding: "utf-8", mode: 0o600 });
  const old = (await fs.readdir(dir)).filter((f) => /\.(?:log|txt|json)$/.test(f)).sort();
  for (const name of old.slice(0, Math.max(0, old.length - KEPT_OUTPUTS))) {
    await fs.rm(path.join(dir, name), { force: true });
  }
  return file;
}

/**
 * Saves the untouched output so nothing is lost, and returns its path, as short as a shell takes it.
 * Not a ".log" file: reading one of those is shortened too.
 */
export async function saveRawOutput(raw: string): Promise<string> {
  const file = await keep(raw, ".txt");
  const inHome = path.relative(os.homedir(), file);
  return (inHome.startsWith("..") || path.isAbsolute(inHome) ? file : `~/${inHome}`).replace(/\\/g, "/");
}

/** A saving whose tokens are not counted yet. */
export interface UncountedSaving extends Omit<SavingEntry, "before" | "after"> {
  before: string;
  after: string;
}

/** Loading the tokenizer takes a third of a second, so a background process does the counting; its job file is there until it is done. */
export async function recordSavingLater(saving: UncountedSaving): Promise<void> {
  const job = await keep(JSON.stringify(saving), ".json");
  spawn(process.execPath, [fileURLToPath(new URL("./countSaving.js", import.meta.url)), job], {
    cwd: os.homedir(), // a process locks its folder on Windows, so not a project's and not the store
    detached: true,
    stdio: "ignore",
    windowsHide: true,
  }).unref();
}

export async function recordSaving(entry: SavingEntry): Promise<void> {
  await fs.mkdir(storeDir(), { recursive: true });
  await fs.appendFile(savingsFile(), `${JSON.stringify(entry)}\n`, "utf-8");
}

/** The end of a file, or all of it when it is short. */
async function readEnd(file: string, bytes: number): Promise<string> {
  const handle = await fs.open(file);
  try {
    const { size } = await handle.stat();
    const from = Math.max(0, size - bytes);
    const { buffer, bytesRead } = await handle.read(Buffer.alloc(size - from), 0, size - from, from);
    return buffer.toString("utf-8", 0, bytesRead);
  } finally {
    await handle.close();
  }
}

/** Reads a JSON-lines file, or only its last lines. Lines that are not complete JSON are skipped. */
export async function readJsonLines<T>(file: string, lastBytes = Infinity): Promise<T[]> {
  const raw = await (lastBytes === Infinity ? fs.readFile(file, "utf-8") : readEnd(file, lastBytes)).catch(() => "");
  return raw.split("\n").flatMap((line) => {
    if (!line.trim()) return [];
    try {
      return [JSON.parse(line) as T];
    } catch {
      return [];
    }
  });
}

export function readSavings(lastBytes?: number): Promise<SavingEntry[]> {
  return readJsonLines<SavingEntry>(savingsFile(), lastBytes);
}
