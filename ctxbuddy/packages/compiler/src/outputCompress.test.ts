import assert from "node:assert/strict";
import test from "node:test";
import { classifyCommand, compressOutput } from "./outputCompress.js";

const PASSING = Array.from({ length: 40 }, (_, i) => `  ✓ adds item number ${i} to the cart (3 ms)`);

test("test output keeps failures and the summary, drops passing tests and library frames", () => {
  const raw = [
    "> shop@1.0.0 test",
    ...PASSING,
    "  ✕ totals an empty cart (4 ms)",
    "    Expected: 0",
    "    Received: undefined",
    "      at Object.<anonymous> (test/cart.test.js:12:20)",
    "      at Promise.then.completed (node_modules/jest-circus/build/utils.js:298:28)",
    "Tests:       1 failed, 40 passed, 41 total",
  ].join("\n");
  const { text, changed } = compressOutput("npm test", raw);
  assert.ok(changed);
  for (const kept of ["totals an empty cart", "Expected: 0", "Received: undefined", "test/cart.test.js:12:20", "1 failed, 40 passed"]) {
    assert.ok(text.includes(kept), kept);
  }
  assert.ok(!text.includes("item number 7"));
  assert.ok(!text.includes("jest-circus"));
});

test("TAP details are dropped for passing tests and kept for failing ones", () => {
  const block = (word: string) => ["  ---", `  duration_ms: 1`, `  error: '${word}'`, "  ..."];
  const raw = [
    ...Array.from({ length: 12 }, (_, i) => [`ok ${i + 1} - case number ${i}`, ...block("fine")]).flat(),
    "not ok 13 - breaks",
    ...block("boom"),
  ].join("\n");
  const { text } = compressOutput("node --test dist", raw);
  assert.ok(text.includes("not ok 13 - breaks") && text.includes("boom"));
  assert.ok(!text.includes("fine"));
});

test("type errors are grouped by file without losing one", () => {
  const raw = Array.from({ length: 12 }, (_, i) => `src/services/orderService.ts(${i + 1},5): error TS2322: Type ${i} is wrong.`).join("\n");
  const { text } = compressOutput("npx tsc --noEmit", raw);
  assert.equal(text.match(/orderService\.ts/g)?.length, 1);
  assert.equal(text.match(/TS2322/g)?.length, 12);
  assert.ok(text.includes("  12:5 error TS2322: Type 11 is wrong."));
});

test("search results keep every match", () => {
  const raw = Array.from({ length: 30 }, (_, i) => `packages/router/src/providerSettings.ts:${i + 1}:const value${i} = 1;`).join("\n");
  const { text } = compressOutput("grep -rn value packages", raw);
  for (let i = 0; i < 30; i++) assert.ok(text.includes(`const value${i} = 1;`));
});

test("git log and git diff are compacted; a log with a patch keeps its messages", () => {
  const entry = (i: number) => `commit ${String(i).repeat(40)}\nAuthor: A B <a@b.c>\nDate:   Fri Dec 18 09:0${i}:00 2026 +0530\n\n    Subject ${i}\n\n    Long body ${"x".repeat(80)}\n      - indented point\n`;
  const log = [1, 2, 3, 4].map(entry).join("\n");
  const { text } = compressOutput("git log -4", log);
  assert.equal(text.split("\n").length, 4);
  assert.ok(text.startsWith("111111111 Fri Dec 18 09:01:00 2026 A B: Subject 1"));

  const patchLog = `${log}\ndiff --git a/x b/x\n+line`;
  const patch = compressOutput("git log -p", patchLog).text;
  assert.equal(patch.match(/Long body x+\n {6}- indented point/g)?.length, 4);
  assert.ok(patch.endsWith("diff --git a/x b/x\n+line"));

  const diff = ["diff --git a/src/a.ts b/src/a.ts", "@@ -1 +1 @@", "-old", "+new", "diff --git a/package-lock.json b/package-lock.json", ...Array.from({ length: 50 }, (_, i) => `+  "dep${i}": "1.0.0",`)].join("\n");
  const small = compressOutput("git diff", diff).text;
  assert.ok(small.includes("-old\n+new") && small.includes("(50 lines of a generated file left out)"));
});

test("very long output keeps error lines from the middle", () => {
  const lines = Array.from({ length: 900 }, (_, i) => `step ${i} of the bundle`);
  lines[450] = "Error: cannot resolve ./missing";
  lines[500] = "ConnectionError: db down";
  const { text } = compressOutput("npm run build", lines.join("\n"));
  assert.ok(text.includes("cannot resolve ./missing") && text.includes("ConnectionError: db down"));
  assert.ok(text.split("\n").length < 140);
});

test("anything unrecognised, piped or short is returned unchanged", () => {
  const long = "same line\n".repeat(500);
  for (const cmd of ["cat src/a.ts", "node script.js", "npm test | tail -5", "npm test > out.txt", "cat $(ls)", "npm test && cat a.txt"]) {
    assert.equal(classifyCommand(cmd), null, cmd);
    assert.equal(compressOutput(cmd, long).text, long);
  }
  assert.equal(compressOutput("npm test", "  ✓ ok").changed, false);
});

test("commands are recognised with cd, env vars and chaining", () => {
  assert.equal(classifyCommand('cd "/c/my app" && CI=1 npm test 2>&1'), "test");
  assert.equal(classifyCommand("npm run build && npm test"), "test");
  assert.equal(classifyCommand("./mvnw -q test"), "test");
  assert.equal(classifyCommand("npm ci"), "install");
  assert.equal(classifyCommand("git status"), "git-status");
});

test("file lists keep every name, without rights, owners and dates", () => {
  const ls = ["total 40", "drwxr-xr-x 1 me 197121 0 Dec 21 10:00 ./", "drwxr-xr-x 1 me 197121 0 Dec 21 10:00 src/"]
    .concat(Array.from({ length: 20 }, (_, i) => `-rw-r--r-- 1 me 197121 ${2048 * (i + 1)} Dec 21 10:0${i % 10} file ${i}.ts`))
    .join("\n");
  const { text } = compressOutput("ls -la", ls);
  assert.ok(text.startsWith("./\nsrc/\nfile 0.ts 2K") || text.startsWith("src/\nfile 0.ts 2K"), text.slice(0, 60));
  for (let i = 0; i < 20; i++) assert.ok(text.includes(`file ${i}.ts`));

  const found = Array.from({ length: 30 }, (_, i) => `./src/components/Part${i}.tsx`)
    .concat(Array.from({ length: 50 }, (_, i) => `./node_modules/a/f${i}.js`))
    .join("\n");
  const list = compressOutput("find . -name '*.tsx'", found).text;
  assert.match(list, /^\.\/src\/components\/: Part0\.tsx Part1\.tsx/);
  assert.match(list, /node_modules\/: 50 entries/);
  assert.equal(classifyCommand("find . -name x -delete"), null);
  assert.equal(classifyCommand("find . -exec rm {} +"), null);
});

test("container tables lose padding and the columns that do not matter", () => {
  const row = (id: string, name: string) =>
    `${id.padEnd(15)}${"postgres:16".padEnd(14)}${'"docker-entrypoint.s…"'.padEnd(25)}${"3 weeks ago".padEnd(14)}${"Up 2 hours".padEnd(13)}${"5432/tcp".padEnd(11)}${name}`;
  const head = `${"CONTAINER ID".padEnd(15)}${"IMAGE".padEnd(14)}${"COMMAND".padEnd(25)}${"CREATED".padEnd(14)}${"STATUS".padEnd(13)}${"PORTS".padEnd(11)}NAMES`;
  const raw = [head, ...Array.from({ length: 6 }, (_, i) => row(`abc${i}`, `db-${i}`))].join("\n");
  const { text } = compressOutput("docker ps", raw);
  assert.equal(text.split("\n")[1], "abc0  postgres:16  Up 2 hours  5432/tcp  db-0");
  assert.equal(classifyCommand("kubectl get pods -o yaml"), null);
});

test("repeated log lines are counted, and different status codes are not merged", () => {
  const raw = Array.from({ length: 60 }, (_, i) => [
    `2026-12-21T10:00:${String(i).padStart(2, "0")}Z GET /health 200 ${i + 1} ms`,
    `2026-12-21T10:00:${String(i).padStart(2, "0")}Z GET /orders ${i === 30 ? 500 : 200} ${i + 9} ms`,
  ]).flat().join("\n");
  const { text } = compressOutput("docker logs shop", raw);
  assert.equal(text.split("\n").length, 3);
  assert.match(text, /GET \/health 200 1 ms \(x60 alike\)/);
  assert.match(text, /GET \/orders 500 39 ms$/m);
});

test("linters are grouped by file, and make runs only known targets", () => {
  const raw = Array.from({ length: 20 }, (_, i) => `src/app/services/billing.py:${i + 1}:5: F401 unused import ${i}`).join("\n");
  const { text } = compressOutput("ruff check .", raw);
  assert.equal(text.split("\n")[0], "src/app/services/billing.py");
  assert.equal(classifyCommand("make test"), "test");
  assert.equal(classifyCommand("make"), "build");
  assert.equal(classifyCommand("make deploy"), null);
  assert.equal(classifyCommand("terraform apply"), null);
});

test("pytest keeps failures and the result line, without header and progress", () => {
  const head = [
    `${"=".repeat(29)} test session starts ${"=".repeat(29)}`,
    "platform linux -- Python 3.13.7, pytest-9.1.1, pluggy-1.6.0",
    "rootdir: /home/me/projects/shop/services/checkout",
    "plugins: anyio-4.15.1, asyncio-1.4.0",
    "asyncio: mode=Mode.STRICT, debug=False, asyncio_default_fixture_loop_scope=None",
    "collected 40 items",
    "",
  ];
  const pass = [...head, "tests/test_cart.py ...................................... [100%]", "", `${"=".repeat(29)} 40 passed in 0.08s ${"=".repeat(30)}`];
  assert.equal(compressOutput("pytest", pass.join("\n")).text, "=== 40 passed in 0.08s ===");

  const fail = [
    ...head,
    "tests/test_cart.py ..............F......................... [100%]",
    "",
    `${"=".repeat(35)} FAILURES ${"=".repeat(35)}`,
    `${"_".repeat(30)} test_total ${"_".repeat(30)}`,
    "",
    "    def test_total():",
    ">       assert total() == 15",
    "E       assert 30 == 15",
    "",
    "tests/test_cart.py:59: AssertionError",
    `${"=".repeat(27)} short test summary info ${"=".repeat(27)}`,
    "FAILED tests/test_cart.py::test_total - assert 30 == 15",
    `${"=".repeat(26)} 1 failed, 39 passed in 0.28s ${"=".repeat(26)}`,
  ];
  const { text } = compressOutput("python -m pytest", fail.join("\n"));
  assert.ok(text.startsWith("=== FAILURES ===\n___ test_total ___"), text);
  for (const kept of ["def test_total()", "E       assert 30 == 15", "test_cart.py:59", "=== 1 failed, 39 passed in 0.28s ==="]) {
    assert.ok(text.includes(kept), kept);
  }
  // Only pytest's own header goes: other test runners may print the same words.
  const other = [...PASSING, "plugins: none loaded"].join("\n");
  assert.ok(compressOutput("npm test", other).text.includes("plugins: none loaded"));
});

test("runtime frames of a failing Node test are dropped, the frame in the test stays", () => {
  const raw = [
    "TAP version 13",
    ...Array.from({ length: 20 }, (_, i) => `ok ${i + 1} - case number ${i}`),
    "not ok 21 - adds",
    "  ---",
    "  failureType: 'testCodeFailure'",
    "  error: '2 !== 3'",
    "  stack: |-",
    "    TestContext.<anonymous> (/app/test/cart.test.js:76:10)",
    "    Test.runInAsyncScope (node:async_hooks:214:14)",
    "    async Test.processPendingSubtests (node:internal/test_runner/test:744:7)",
    "    (node:4242) Warning: something else",
    "  ...",
    "# fail 1",
    "# todo 0",
  ].join("\n");
  const { text } = compressOutput("node --test", raw);
  for (const kept of ["not ok 21 - adds", "2 !== 3", "cart.test.js:76:10", "(node:4242) Warning", "# fail 1"]) assert.ok(text.includes(kept), kept);
  for (const gone of ["async_hooks", "processPendingSubtests", "testCodeFailure", "todo"]) assert.ok(!text.includes(gone), gone);
});

test("git status keeps every file and its state, and needs no pointer to the original", () => {
  const raw = [
    "On branch main",
    "Your branch is up to date with 'origin/main'.",
    "",
    "Changes to be committed:",
    '  (use "git restore --staged <file>..." to unstage)',
    "\trenamed:    a.ts -> b.ts",
    "",
    "Changes not staged for commit:",
    '  (use "git add <file>..." to update what will be committed)',
    "\tmodified:   src/my file.ts",
    "",
    "Untracked files:",
    '  (use "git add <file>..." to include in what will be committed)',
    "\tnotes/",
    "",
  ].join("\n");
  const status = compressOutput("git status", raw);
  assert.equal(
    status.text,
    "On branch main\nUp to date with origin/main\nStaged:\n renamed: a.ts -> b.ts\nNot staged:\n modified: src/my file.ts\nUntracked files:\n notes/"
  );
  assert.ok(status.complete);
  assert.equal(compressOutput("git status", "On branch main\nnothing to commit, working tree clean\n").changed, false);
});

test("ls -R is grouped by folder with every name", () => {
  const folder = (name: string) => [`./src/${name}:`, ...Array.from({ length: 12 }, (_, i) => `${name}File${i}.ts`), ""];
  const { text, complete } = compressOutput("ls -R src", ["./src:", "cart", "order", "", ...folder("cart"), ...folder("order")].join("\n"));
  const lines = text.split("\n");
  assert.equal(lines.length, 3);
  assert.equal(lines[0], "./src/: cart order");
  assert.ok(lines[1].startsWith("./src/cart/: cartFile0.ts cartFile1.ts") && lines[2].endsWith("orderFile11.ts"));
  assert.ok(complete);
  const spaces = ["./src:", ...Array.from({ length: 40 }, (_, i) => `file number ${i}.ts`)].join("\n");
  assert.equal(compressOutput("ls -R", spaces).changed, false);
});

test("cargo test keeps the panics, the failing names and the counts", () => {
  const result = (word: string, passed: number, failed: number, ignored = 0) =>
    `test result: ${word}. ${passed} passed; ${failed} failed; ${ignored} ignored; 0 measured; 0 filtered out; finished in 0.01s`;
  const raw = [
    "   Compiling shop v0.1.0 (/home/me/shop)",
    "    Finished `test` profile [unoptimized + debuginfo] target(s) in 0.03s",
    "     Running unittests src/lib.rs (target/debug/deps/shop-ac154df3851b3c23)",
    "",
    "running 21 tests",
    ...Array.from({ length: 20 }, (_, i) => `test tests::rule_${i} ... ok`),
    "test tests::total ... FAILED",
    "test tests::slow ... ignored",
    "",
    "failures:",
    "",
    "---- tests::total stdout ----",
    "thread 'tests::total' panicked at src/lib.rs:101:9:",
    "  left: 50",
    " right: 25",
    "",
    "failures:",
    "    tests::total",
    "",
    result("FAILED", 20, 1, 1),
    "",
    "   Doc-tests shop",
    "",
    "running 0 tests",
    "",
    result("ok", 0, 0),
  ].join("\n");
  const { text } = compressOutput("cargo test", raw);
  assert.equal(
    text,
    [
      "test tests::slow ... ignored",
      "",
      "failures:",
      "",
      "---- tests::total stdout ----",
      "thread 'tests::total' panicked at src/lib.rs:101:9:",
      "  left: 50",
      " right: 25",
      "",
      "failures:",
      "    tests::total",
      "",
      "test result: FAILED. 20 passed; 1 failed; 1 ignored; finished in 0.01s",
    ].join("\n")
  );
});

test("a script of several commands: search matches are grouped, the source it prints stays exact", () => {
  const code = "export function add(a, b) {\n\n\n    return a + b;   \n}";
  const matches = [1, 2, 3, 4].map((n) => `packages/compiler/src/outputCompress.ts:${n}0:    const x${n} = 1;`);
  const raw = `${matches.join("\n")}\nother/file.ts:3:const y = 2;\n${code}\n12:30:45 done\n12:30:46 done`;
  const res = compressOutput("grep -rn const packages | head -20; sed -n 1,9p a.ts", raw);
  assert.equal(res.kind, "mixed");
  assert.ok(res.complete);
  assert.ok(res.text.startsWith("packages/compiler/src/outputCompress.ts\n 10:    const x1 = 1;\n 20:"));
  assert.ok(res.text.includes("\nother/file.ts:3:const y = 2;\n"));
  assert.ok(res.text.endsWith(`${code}\n12:30:45 done\n12:30:46 done`));
  assert.equal(compressOutput("sed -n 1,9p a.ts; cat b.ts", raw).changed, false, "no search in the script");
});

test("a script with ls -l keeps every name and leaves other lines alone", () => {
  const rows = Array.from({ length: 12 }, (_, i) => `-rw-r--r-- 1 someone 197121 ${2048 * (i + 1)} Dec 22 10:0${i % 10} file ${i}.ts`);
  const raw = `total 48\ndrwxr-xr-x 1 someone 197121 0 Dec 22 10:00 ./\ndrwxr-xr-x 1 someone 197121 0 Dec 22 10:00 src/\n${rows.join("\n")}\ntotal 5 orders`;
  const res = compressOutput("cd app && ls -la | head -40; tail -1 orders.txt", raw);
  assert.ok(res.changed && !res.complete);
  assert.ok(res.text.startsWith("src/\nfile 0.ts 2K\n"));
  for (let i = 0; i < 12; i++) assert.ok(res.text.includes(`file ${i}.ts `));
  assert.ok(res.text.endsWith("\ntotal 5 orders"));
});

test("a very long data line keeps its two ends, a long paragraph stays whole", () => {
  const data = `{"start":1,${"\"k\":12345,".repeat(400)}"end":2}`;
  const prose = "This paragraph is long but a person wrote it to be read. ".repeat(40);
  const res = compressOutput("cat a.json; cat README.md", `${data}\n${prose}`);
  assert.ok(res.changed && !res.complete);
  assert.ok(res.text.includes('{"start":1,') && res.text.includes('"end":2}'));
  assert.ok(res.text.includes(prose));
  assert.ok(res.text.length < prose.length + 700);
});

test("paths in a script are folded by folder, and bare folder names stay as they are", () => {
  const files = Array.from({ length: 20 }, (_, i) => `packages/web/src/components/cartComponent${i}.tsx`);
  const raw = ["analytics/", "cmds/", "core/", ...files, "done"].join("\n");
  const res = compressOutput("fd --type d --max-depth 1; fd -e tsx . packages; cat notes.txt", raw);
  assert.equal(res.kind, "mixed");
  assert.ok(res.text.startsWith("analytics/\ncmds/\ncore/\npackages/web/src/components/: cartComponent0.tsx cartComponent1.tsx"), res.text);
  for (let i = 0; i < 20; i++) assert.ok(res.text.includes(` cartComponent${i}.tsx`));
  assert.ok(res.text.endsWith("\ndone"));
});
