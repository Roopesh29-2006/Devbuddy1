/** `ctx-compile filters`: list, check, trust and try the filters people wrote themselves. */
import path from "node:path";
import { BUILT_IN_FILTERS, compressOutput, failedTests } from "@ctx-compile/compiler/output";
import { cliCommand } from "./devbuddy.js";
import { filterFiles, parseFilters, PROJECT_FILE, setTrust, userFile } from "./filters.js";

const EXAMPLE = `filters:
  deploy:
    command: '^npm run deploy\\b'       # which commands; patterns go in single quotes
    drop: ['^uploading ', '^\\s*$']     # lines to leave out; error lines stay unless named here
    tests:
      - input: |
          uploading a.js
          live at https://shop.example
        expect: live at https://shop.example`;

/** Control characters could hide a part of the file from the person who reads it. */
const visible = (text: string) =>
  // eslint-disable-next-line no-control-regex
  text.replace(/\r\n/g, "\n").replace(/[\u0000-\u0008\u000b-\u001f\u007f-\u009f\u200b-\u200f\u202a-\u202e\u2066-\u2069]/g, "\ufffd");

const plural = (n: number, what: string) => `${n} ${what}${n === 1 ? "" : "s"}`;
const indent = (text: string) => text.split("\n").map((l) => `        ${l}`);

export interface FilterCheck {
  text: string;
  ok: boolean;
}

/** Every file with its filters, what is wrong with them, and the result of their tests. */
export async function checkFilters(dir: string): Promise<FilterCheck> {
  const out: string[] = [];
  let ok = true;
  for (const source of filterFiles(dir)) {
    const { filters, problems } = await parseFilters(source);
    out.push(`${source.file} (${!source.project ? "yours" : source.trusted ? "project, trusted" : "project, NOT TRUSTED and so not used"})`);
    for (const f of filters) {
      const failed = failedTests(f);
      const tests = f.tests?.length ?? 0;
      const state = failed.length > 0 ? `${failed.length} of ${plural(tests, "test")} FAILED` : tests > 0 ? `${plural(tests, "test")} passed` : "no tests";
      out.push(`  ${f.name}: ${visible(f.command.source)} (${state})`);
      for (const t of failed) out.push("      expected:", ...indent(visible(t.expect.trim())), "      got:", ...indent(visible(t.got)));
      if (failed.length > 0) ok = false;
    }
    for (const p of problems) out.push(`  PROBLEM ${visible(p)}`);
    if (problems.length > 0) ok = false;
    if (!source.trusted) out.push(`  Read it, then allow it: ${cliCommand(`filters trust "${path.dirname(source.file)}"`)}`);
  }
  if (out.length === 0) {
    out.push(`No filters of your own yet. Write them in ${userFile()}, or in ${PROJECT_FILE} in a project to share them:`, "", EXAMPLE);
  }
  out.push("", `Built in: ${BUILT_IN_FILTERS.map((f) => f.name).join(", ")}, and the rules for git, tests, builds, searches, lists and logs.`);
  return { text: out.join("\n"), ok };
}

/** Shows the project's file and allows (or forbids) exactly this version of it. */
export async function trustFilters(dir: string, trusted: boolean): Promise<string> {
  const source = filterFiles(dir).find((f) => f.project);
  if (!source) throw new Error(`filters: no ${PROJECT_FILE} in ${path.resolve(dir)} or above it`);
  await setTrust(source, trusted);
  if (!trusted) return `${source.file} is no longer used.`;
  const { problems } = await parseFilters(source);
  return [
    visible(source.text).trimEnd(),
    "",
    ...problems.map((p) => `PROBLEM ${visible(p)}`),
    `The file above now decides what Claude reads from these commands: ${source.file}`,
    `After any change it has to be allowed again. To take it back: ${cliCommand(`filters untrust "${path.dirname(source.file)}"`)}`,
  ].join("\n");
}

/** What Claude would read from this output, with the filters of every file, trusted or not. */
export async function tryFilters(dir: string, command: string, raw: string): Promise<{ text: string; note: string }> {
  const parsed = await Promise.all(filterFiles(dir).map(parseFilters));
  const result = compressOutput(command, raw, parsed.flatMap((p) => p.filters));
  const problems = parsed.flatMap((p) => p.problems);
  const off = problems.length > 0 ? `. Switched off because of a mistake: ${visible(problems.join("; "))}` : "";
  if (!result.changed) return { text: raw, note: `Not changed: no rule makes this output shorter${off}` };
  const { countTokens } = await import("@ctx-compile/compiler/tokens");
  const note = `${result.kind}: ${countTokens(raw)} -> ${countTokens(result.text)} tokens`;
  return { text: result.text, note: `${note}${result.complete ? "" : ", and one line that says where the full output is"}${off}` };
}
