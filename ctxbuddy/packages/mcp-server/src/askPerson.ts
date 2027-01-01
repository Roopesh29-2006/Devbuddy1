import type { ChildProcess } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { storeDir } from "./store.js";

/**
 * The yes for a check of the user's app, in Claude Code's question window. No window, no answer in time, an automatic mode,
 * or anything unexpected is a no. It is not proof of a person: an Elicitation hook in Claude Code's settings could answer.
 */

export const ASK_MARK = "DEVBUDDY ASKS ";
/** Nobody at the computer: the question goes away and counts as a no. */
export const ANSWER_MS = 10 * 60_000;
/** Between the hook that saw the mode and the question lies at most the permission prompt. */
const MODE_MS = 15 * 60_000;
const NO = "No";

export interface Question {
  number: number;
  question: string;
  /** What a yes is called here. */
  yes: string;
  covers: string[];
  checksum: string;
}

export interface Answer {
  yes: boolean;
  /** Why it is a no; safe to show. */
  why?: string;
}

/** The part of the MCP server that is used here; a seam for tests. */
export interface Asker {
  getClientCapabilities(): { elicitation?: unknown } | undefined;
  elicitInput(
    params: { mode?: "form"; message: string; requestedSchema: { type: "object"; properties: Record<string, never>; required?: string[] } },
    options?: { timeout?: number }
  ): Promise<{ action: string; content?: Record<string, unknown> }>;
}

const modeFile = (): string => path.join(storeDir(), "claude-mode.json");

/** Claude must not write the mode, the files of a check, or what the person called normal. */
export function keptFile(file: string): boolean {
  const at = (f: string) => {
    let rest = "";
    let dir = path.resolve(f);
    while (!fs.existsSync(dir) && path.dirname(dir) !== dir) {
      rest = path.join(path.basename(dir), rest);
      dir = path.dirname(dir);
    }
    return path.join(fs.realpathSync.native(dir), rest).replace(/[\\/]+$/, "").toLowerCase();
  };
  const it = at(file);
  return it === at(modeFile()) || it.startsWith(at(path.join(storeDir(), "checks")) + path.sep) || /[\\/]checks[\\/][0-9a-f]{16}[\\/]remembered\.(json|part)$/.test(it);
}

/** Written by the hook, which is the only one that is told Claude Code's mode. */
export function noteMode(mode: string, now = Date.now()): void {
  fs.mkdirSync(path.dirname(modeFile()), { recursive: true });
  fs.writeFileSync(modeFile(), JSON.stringify({ mode, at: now }), "utf-8");
}

/** Null when a person is asked before things happen; else why not. The note counts once. */
export function automatic(now = Date.now()): string | null {
  let note: { mode?: unknown; at?: unknown };
  try {
    note = JSON.parse(fs.readFileSync(modeFile(), "utf-8"));
    fs.rmSync(modeFile(), { force: true });
  } catch {
    return "DevBuddy can't tell whether Claude Code is in an automatic mode, because its hook did not run. Run DevBuddy's setup for this project again and restart Claude Code";
  }
  if (typeof note?.at !== "number" || now - note.at > MODE_MS || note.at > now + 1000) return "what DevBuddy knows about Claude Code's mode is too old. Try again";
  if (note.mode !== "default") return `Turn auto mode off with Shift+Tab, then ask again. (Claude Code is in the mode "${String(note.mode)}"; DevBuddy asks only in the normal one.)`;
  return null;
}

export function message(q: Question): string {
  return [q.question, "", "Your yes covers exactly this:", ...q.covers.map((c) => `- ${c}`), "", `Checksum ${q.checksum.slice(0, 12)}. Any change needs a new yes.`].join("\n");
}

export async function askPerson(server: Asker, q: Question, mode: string | null, waitMs = ANSWER_MS): Promise<Answer> {
  if (mode) return { yes: false, why: mode };
  if (typeof q.yes !== "string" || q.yes === NO) return { yes: false, why: "the question is not complete" };
  if (!server.getClientCapabilities()?.elicitation) {
    return { yes: false, why: "this program can't show a question window, so nobody could say yes" };
  }
  const choice = { type: "string", title: "Your answer", enum: [NO, q.yes], default: NO } as never;
  try {
    const r = await server.elicitInput(
      { mode: "form", message: message(q), requestedSchema: { type: "object", properties: { answer: choice }, required: ["answer"] } },
      { timeout: waitMs }
    );
    if (r.action === "accept" && r.content?.answer === q.yes) return { yes: true };
    return { yes: false, why: r.action === "accept" || r.action === "decline" ? "you said no" : "the question was closed without an answer" };
  } catch {
    return { yes: false, why: "nobody answered the question, which counts as a no" };
  }
}

/** Shows DevBuddy's questions to the person and passes the answers back. Other lines go to `line`. */
export function passQuestions(child: Pick<ChildProcess, "stdout" | "stdin">, ask: (q: Question) => Promise<Answer>, line: (l: string) => void): void {
  let rest = "";
  let turn = Promise.resolve();
  const one = (l: string) => {
    if (!l.startsWith(ASK_MARK)) return line(l);
    turn = turn.then(async () => {
      let answer = "no";
      try {
        const q = JSON.parse(l.slice(ASK_MARK.length)) as Question;
        const a = await ask(q);
        line(a.yes ? "You said yes." : `Not run: ${a.why ?? "you said no"}.`);
        if (a.yes) answer = `yes ${q.number} ${q.checksum}`;
      } catch {
        line("Not run: the question could not be shown.");
      }
      child.stdin?.write(`${answer}\n`);
    });
  };
  child.stdout?.on("data", (chunk: Buffer | string) => {
    const parts = (rest + String(chunk)).split(/\r?\n/);
    rest = parts.pop() ?? "";
    parts.forEach(one);
  });
  child.stdout?.on("end", () => {
    if (rest) one(rest);
    rest = "";
  });
}
