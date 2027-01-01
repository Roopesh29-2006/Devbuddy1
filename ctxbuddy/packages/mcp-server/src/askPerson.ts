import type { ChildProcess } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { storeDir } from "./store.js";

/** DevBuddy's questions, one line each, and the answers that go back to it. The person answers on a page in the browser. */

export const ASK_MARK = "DEVBUDDY ASKS ";

export interface Question {
  number: number;
  question: string;
  covers: string[];
  /** Of the start command and the files that DevBuddy read. */
  checksum: string;
  about?: { kind?: string; commit?: string; files?: string[]; postgres?: boolean; seconds?: number; before?: Earlier };
}

/** The check that is done again after a fix. `before`: what each test gave, in DevBuddy's words. */
export interface Earlier {
  date: string;
  commit: string;
  seconds: number;
  tests: { name: string; before: string; runs: number }[];
}

/** Claude must not write the files of a check, or what the person called normal. */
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
  return it.startsWith(at(path.join(storeDir(), "checks")) + path.sep) || /[\\/]checks[\\/][0-9a-f]{16}[\\/](?:remembered|last)\.(json|part)$/.test(it);
}

/** Passes DevBuddy's questions to `ask` and the answers back; anything that goes wrong is a no. Other lines go to `line`. */
export function passQuestions(child: Pick<ChildProcess, "stdout" | "stdin">, ask: (q: Question) => Promise<boolean>, line: (l: string) => void): void {
  let rest = "";
  let turn = Promise.resolve();
  const one = (l: string) => {
    if (!l.startsWith(ASK_MARK)) return line(l);
    turn = turn.then(async () => {
      let answer = "no";
      try {
        const q = JSON.parse(l.slice(ASK_MARK.length)) as Question;
        if ((await ask(q)) === true) answer = `yes ${q.number} ${q.checksum}`;
      } catch {
        // not a question that can be shown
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
