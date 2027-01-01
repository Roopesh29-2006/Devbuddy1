import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { PassThrough } from "node:stream";
import { after, test } from "node:test";
import { passQuestions, type Question } from "./askPerson.js";
import { handleHook } from "./hookLogic.js";

const home = fs.mkdtempSync(path.join(os.tmpdir(), "ask-person-"));
process.env.CTX_COMPILE_HOME = home;
after(() => fs.rmSync(home, { recursive: true, force: true }));

const Q: Question = { number: 2, question: "Check 1 pair?", covers: ["Test: a + a", "Rule: stock"], checksum: "f".repeat(64) };

test("check my app works in every mode: the hook lets its tools through", async () => {
  for (const permission_mode of ["default", "auto", "acceptEdits", "dontAsk", "bypassPermissions", "plan", undefined]) {
    const out = await handleHook({ hook_event_name: "PreToolUse", tool_name: "mcp__ctx-compile__check_app_run", permission_mode, tool_input: {} } as never);
    assert.equal(out, null, String(permission_mode));
  }
});

test("Claude can't start a check from its terminal, or call a result normal there", async () => {
  const run = (command: string) => handleHook({ hook_event_name: "PreToolUse", tool_name: "Bash", tool_input: { command } });
  for (const c of ["echo y | java -jar x/devbuddy-agent.jar consistency check --actions a.yml", 'java -jar d.jar "consistency" "check"', "java -jar d.jar consistency normal --test x"]) {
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
  passQuestions({ stdout, stdin } as never, async (q) => (asked.push(q.number), q.number === 1), (l) => lines.push(l));
  const one = `DEVBUDDY ASKS ${JSON.stringify({ ...Q, number: 1 })}\n`;
  stdout.write("Starting\r\n" + one.slice(0, 20));
  stdout.write(one.slice(20) + `DEVBUDDY ASKS ${JSON.stringify(Q)}\nDEVBUDDY ASKS {broken\n`);
  stdout.end("last line");
  await new Promise((r) => setTimeout(r, 50));
  assert.deepEqual(asked, [1, 2]);
  assert.equal(String(stdin.read()), `yes 1 ${Q.checksum}\nno\nno\n`);
  assert.deepEqual(lines, ["Starting", "last line"]);
});
