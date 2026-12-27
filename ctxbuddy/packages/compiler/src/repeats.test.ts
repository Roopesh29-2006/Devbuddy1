import assert from "node:assert/strict";
import test from "node:test";
import { foldRepeats, lineKeys, newWindow } from "./repeats.js";

const code = Array.from({ length: 30 }, (_, i) => `export const value${i} = computeTheValue(${i}) + offsetOf(${i});`);
const shown = (text: string) => new Set(lineKeys(text));

test("lines that were shown in the same order are left out, with their first and last line kept", () => {
  const text = ["new first line", ...code, "new last line"].join("\n");
  const out = foldRepeats(text, shown(code.join("\n")), "Ask again.")!;
  assert.equal(out.split("\n").length, 5);
  assert.match(out, /^new first line\n.*value0 .*\n\[ctx-compile: 28 lines left out here;.*Ask again\.\]\n.*value29 .*\nnew last line$/);
});

test("a changed line, another order and short runs stay", () => {
  const before = shown(code.join("\n"));
  assert.equal(foldRepeats([...code].reverse().join("\n"), before, ""), null);
  assert.equal(foldRepeats(code.slice(0, 6).join("\n"), before, ""), null);
  const changed = [...code];
  changed[15] = "export const value15 = 0;";
  assert.match(foldRepeats(changed.join("\n"), before, "")!, /value15 = 0;/);
});

test("line numbers do not matter, but numbers in the text do", () => {
  const numbered = (from: number) => code.map((l, i) => `${from + i}\t${l}`).join("\n");
  assert.ok(foldRepeats(numbered(101), shown(numbered(1)), ""));
  const log = (from: number) => Array.from({ length: 20 }, (_, i) => `${from + i * 7}: request answered in the usual time by the server`).join("\n");
  assert.equal(foldRepeats(log(9000), shown(log(1)), ""), null);
});

test("of a file that was shown, only the changed part with a few lines around it is new", () => {
  const changed = [...code];
  changed[15] = "export const value15 = 0;";
  const w = newWindow(changed.join("\n"), shown(code.join("\n")))!;
  assert.ok(w.from <= 12 && w.from > 5 && w.to >= 18 && w.to < 25, JSON.stringify(w));
  assert.equal(newWindow(code.join("\n"), new Set()), null);
  assert.deepEqual(newWindow(code.join("\n"), shown(code.join("\n"))), { from: 0, to: 2 });
});
