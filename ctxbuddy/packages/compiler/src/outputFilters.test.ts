import assert from "node:assert/strict";
import test from "node:test";
import { BUILT_IN_FILTERS, compressOutput, failedTests, filterLines, type OutputFilter } from "./outputCompress.js";
import { printedCommands } from "./shellScript.js";

const lines = (...l: string[]) => l.join("\n");
const deploy: OutputFilter = { name: "deploy", command: /^npm run deploy\b/ };

for (const f of BUILT_IN_FILTERS) {
  test(`built-in filter ${f.name}: its examples hold`, () => {
    assert.ok(f.tests?.length, "has an example");
    assert.deepEqual(failedTests(f), []);
  });
}

test("a filter drops, keeps, rewrites and cuts lines; errors stay unless a drop pattern names them", () => {
  const out = (f: Partial<OutputFilter>, ...raw: string[]) => filterLines({ ...deploy, ...f }, raw);
  assert.deepEqual(out({ drop: [/^up /] }, "up a.js", "done", "up b.js"), ["done"]);
  assert.deepEqual(out({ keep: [/^url /] }, "url x", "chatter", "Error: no disk"), ["url x", "Error: no disk"]);
  assert.deepEqual(out({ keep: [/^url /], drop: [/no disk/] }, "url x", "Error: no disk"), ["url x"]);
  assert.deepEqual(out({ replace: [{ pattern: /^\[\d+\] (\w+)/, with: "$1:" }, { pattern: /^noise$/, with: "" }] }, "[12] web ok", "noise"), ["web: ok"]);
  assert.deepEqual(out({ maxLine: 5 }, "123456789", "1234"), ["12345...", "1234"]);
  assert.deepEqual(out({ headings: [/^== /] }, "== a", "", "== b", "text", "== c"), ["== b", "text"]);
  assert.deepEqual(out({ tail: 2 }, "a", "b", "fatal: x", "c", "d", "e"), ["(2 lines left out)", "fatal: x", "(1 line left out)", "d", "e"]);
  assert.deepEqual(out({ head: 1, tail: 1 }, "a", "b", "c", "d"), ["a", "(2 lines left out)", "d"]);
  assert.deepEqual(out({ drop: [/./], empty: "deployed" }, "a", "b"), ["deployed"]);
  const done = [{ pattern: /^BUILD OK/, show: "built", unless: /^warning/ }];
  assert.deepEqual(out({ instead: done, drop: [/^x/] }, "x", "BUILD OK in 3 s", "y"), ["built"]);
  assert.deepEqual(out({ instead: done, drop: [/^x/] }, "x", "warning: old", "BUILD OK in 3 s"), ["warning: old", "BUILD OK in 3 s"]);
  assert.deepEqual(out({ drop: [/z/], replace: [{ pattern: /z/g, with: "" }] }, "a".repeat(2000) + "z"), ["a".repeat(2000) + "z"], "patterns see the start of a huge line");
  assert.deepEqual(out({ drop: [/^green$/] }, "\u001b[32mgreen\u001b[0m", "10%\rgreen", "blue"), ["blue"], "colours and redraws do not hide a line");
});

test("the user's filter comes first, then the built-in rules for the same command", () => {
  const mine: OutputFilter = { name: "my tests", command: /^npm test\b/, drop: [/^\[dotenv\]/] };
  const raw = lines("[dotenv] 3 variables", ...Array.from({ length: 20 }, (_, i) => `  ✓ adds item ${i}`), "  ✕ totals", "Tests: 1 failed, 20 passed");
  const res = compressOutput("npm test", raw, [mine]);
  assert.equal(res.text, "  ✕ totals\nTests: 1 failed, 20 passed");
  assert.equal(res.kind, "my tests");
  assert.equal(res.complete, false);
});

test("a filter is for the whole output, unless it says its lines are certain", () => {
  const f: OutputFilter = { ...deploy, drop: [/^uploading /], tail: 1 };
  const raw = lines("uploading a.js", "uploading b.js", "started", "live at x", "", "", "uploading is a word in this file");
  assert.equal(compressOutput("npm run deploy", raw, [f]).text, "(1 line left out)\nlive at x");
  assert.equal(compressOutput("npm run deploy; cat notes.md", raw, [f]).changed, false);
  const anywhere = compressOutput("npm run deploy; cat notes.md", raw, [{ ...f, drop: [/^uploading \S+\.js$/], anywhere: true }]);
  assert.equal(anywhere.text, "started\nlive at x\n\n\nuploading is a word in this file", "only single lines go, blank lines stay");
});

test("quiet filters need no pointer, raw filters leave everything alone", () => {
  const f: OutputFilter = { ...deploy, drop: [/^uploading /] };
  const raw = lines("uploading a.js", "live");
  assert.equal(compressOutput("npm run deploy", raw, [f]).complete, false);
  assert.equal(compressOutput("npm run deploy", raw, [{ ...f, quiet: true }]).complete, true);
  const passing = Array.from({ length: 40 }, (_, i) => `  ✓ adds item ${i}`).join("\n");
  assert.equal(compressOutput("npm test", passing, [{ name: "all tests", command: /^npm test/, raw: true }]).changed, false);
  assert.equal(compressOutput("npm test", passing, [{ name: "x", command: /^npm test/, except: /test$/, raw: true }]).changed, true);
});

test("a filter that makes the output longer is ignored", () => {
  const f: OutputFilter = { ...deploy, replace: [{ pattern: /^ok$/, with: "everything went well" }] };
  assert.equal(compressOutput("npm run deploy", "ok\nok", [f]).changed, false);
});

test("the user's version of a built-in filter takes its place", () => {
  const raw = lines(...Array.from({ length: 12 }, (_, i) => `aws_s3_bucket.b${i}: Still creating... [${i}0s elapsed]`), "Apply complete! Resources: 12 added, 0 changed, 0 destroyed.");
  assert.equal(compressOutput("terraform apply -auto-approve", raw).text, "Apply complete! Resources: 12 added, 0 changed, 0 destroyed.");
  assert.equal(compressOutput("terraform apply", raw, [{ name: "terraform", command: /^never$/ }]).changed, false);
});

test("built-in filters also work next to other commands and other rules", () => {
  const layers = Array.from({ length: 10 }, (_, i) => `a1b2c3d4e5f${i}: Pull complete`);
  const res = compressOutput("docker compose up -d && docker compose ps", lines(...layers, " Container shop-db-1  Started", "NAME   IMAGE"));
  assert.equal(res.text, " Container shop-db-1  Started\nNAME   IMAGE");
  assert.ok(res.complete);
  const make = lines(...Array.from({ length: 9 }, (_, i) => `make[${i}]: Entering directory '/app/lib${i}'`), "src/a.c:3:5: error: expected ';'", "src/a.c:9:1: error: unknown type");
  assert.equal(compressOutput("make", make).text, "src/a.c\n  3:5 error: expected ';'\n  9:1 error: unknown type");
});

test("the commands of a script are found, and whether they print everything", () => {
  const of = (script: string) => {
    const { commands, whole } = printedCommands(script);
    return [commands.map((c) => c.text), whole];
  };
  assert.deepEqual(of('cd "my app" && CI=1 npm test 2>&1; echo done'), [["npm test"], true]);
  assert.deepEqual(of('git commit -m "a && b; c | d"'), [['git commit -m "a && b; c | d"'], true]);
  assert.deepEqual(of("git log | head -5"), [["git log"], true]);
  assert.deepEqual(of("git log | grep x"), [["git log", "grep x"], false]);
  assert.deepEqual(of("npm test > log.txt"), [["npm test > log.txt"], false]);
  assert.deepEqual(of("npm test 2>/dev/null"), [["npm test"], true]);
  assert.deepEqual(of("for f in *; do cat $f; done"), [["for f in *", "do cat $f", "done"], false]);
  assert.deepEqual(of("cat <<'E' > a.txt\nnpm test\nE\nls"), [["cat <<'E' > a.txt", "ls"], false]);
  assert.deepEqual(of("echo `date`; ls"), [["ls"], false]);
});
