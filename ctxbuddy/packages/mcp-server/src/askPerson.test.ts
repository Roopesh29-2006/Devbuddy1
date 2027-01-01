import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { PassThrough } from "node:stream";
import { after, beforeEach, test } from "node:test";
import { askPerson, automatic, message, noteMode, passQuestions, type Asker, type Question } from "./askPerson.js";
import { handleHook } from "./hookLogic.js";

const home = fs.mkdtempSync(path.join(os.tmpdir(), "ask-person-"));
process.env.CTX_COMPILE_HOME = home;
after(() => fs.rmSync(home, { recursive: true, force: true }));
beforeEach(() => fs.rmSync(path.join(home, "claude-mode.json"), { force: true }));

const Q: Question = { number: 2, question: "Check 1 pair?", yes: "Yes, run exactly this", covers: ["Test: buy + buy", "Rule: stock"], checksum: "f".repeat(64) };
const asker = (answer: () => Promise<{ action: string; content?: Record<string, unknown> }>, window = true): Asker => ({
  getClientCapabilities: () => (window ? { elicitation: {} } : {}),
  elicitInput: answer,
});

test("only the person's clear yes is a yes", async () => {
  const yes = await askPerson(asker(async () => ({ action: "accept", content: { answer: "Yes, run exactly this" } })), Q, null);
  assert.deepEqual(yes, { yes: true });
  for (const r of [
    { action: "accept", content: { answer: "No" } },
    { action: "accept", content: {} },
    { action: "accept" },
    { action: "decline", content: { answer: "Yes, run exactly this" } },
    { action: "cancel" },
  ]) {
    assert.equal((await askPerson(asker(async () => r), Q, null)).yes, false, JSON.stringify(r));
  }
});

test("no window, no answer in time and an automatic mode are a no, without a question in vain", async () => {
  let asked = 0;
  const yes = async () => (asked++, { action: "accept", content: { answer: "Yes, run exactly this" } });
  assert.match((await askPerson(asker(yes, false), Q, null)).why!, /can't show a question window/);
  assert.match((await askPerson(asker(yes), Q, "automatic")).why!, /automatic/);
  assert.equal(asked, 0);
  let wait: number | undefined;
  const late: Asker = {
    getClientCapabilities: () => ({ elicitation: {} }),
    elicitInput: async (_q, o) => {
      wait = o?.timeout;
      throw new Error("Request timed out");
    },
  };
  assert.match((await askPerson(late, Q, null, 50)).why!, /nobody answered/);
  assert.equal(wait, 50);
});

test("the question shows everything the yes covers", () => {
  const m = message(Q);
  for (const part of ["Check 1 pair?", "- Test: buy + buy", "- Rule: stock", "ffffffffffff", "Any change needs a new yes"]) assert.ok(m.includes(part), part);
});

test("the hook tells the mode, once; every mode but the normal one is automatic", async () => {
  const hook = (mode?: string) => handleHook({ hook_event_name: "PreToolUse", tool_name: "mcp__ctx-compile__check_app_run", permission_mode: mode, tool_input: {} });
  assert.equal(await hook("default"), null);
  assert.equal(automatic(), null);
  assert.match(automatic()!, /hook did not run/, "a note counts once");
  for (const mode of ["auto", "acceptEdits", "dontAsk", "bypassPermissions", "plan", undefined]) {
    await hook(mode);
    assert.match(automatic()!, /Turn auto mode off with Shift\+Tab, then ask again/, String(mode));
  }
  noteMode("default", Date.now() - 16 * 60_000);
  assert.match(automatic()!, /too old/);
  noteMode("default", Date.now() + 60_000);
  assert.match(automatic()!, /too old/);
});

test("Claude can't start a check from its terminal, or write the mode itself", async () => {
  const run = (command: string) => handleHook({ hook_event_name: "PreToolUse", tool_name: "Bash", tool_input: { command } });
  for (const c of ["echo y | java -jar x/devbuddy-agent.jar consistency check --actions a.yml", 'java -jar d.jar "consistency" "check"', "echo {} > ~/.ctx-compile/claude-mode.json"]) {
    const out = await run(c);
    assert.equal(out?.hookSpecificOutput.permissionDecision, "deny", c);
  }
  const other = await run("grep -rn consistency src");
  assert.notEqual(other?.hookSpecificOutput.permissionDecision, "deny");
});

test("questions go to the person and answers back, in order; other lines are kept", async () => {
  const stdout = new PassThrough();
  const stdin = new PassThrough();
  const lines: string[] = [];
  const asked: number[] = [];
  passQuestions({ stdout, stdin } as never, async (q) => (asked.push(q.number), { yes: q.number === 1, why: "you said no" }), (l) => lines.push(l));
  const one = `DEVBUDDY ASKS ${JSON.stringify({ ...Q, number: 1 })}\n`;
  stdout.write("Starting\r\n" + one.slice(0, 20));
  stdout.write(one.slice(20) + `DEVBUDDY ASKS ${JSON.stringify(Q)}\nDEVBUDDY ASKS {broken\n`);
  stdout.end("last line");
  await new Promise((r) => setTimeout(r, 50));
  assert.deepEqual(asked, [1, 2]);
  assert.equal(String(stdin.read()), `yes 1 ${Q.checksum}\nno\nno\n`);
  assert.deepEqual(lines.filter((l) => !l.startsWith("Not run") && !l.startsWith("You said")), ["Starting", "last line"]);
});
