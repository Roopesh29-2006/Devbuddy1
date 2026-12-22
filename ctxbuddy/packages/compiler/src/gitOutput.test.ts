import assert from "node:assert/strict";
import test from "node:test";
import { classifyCommand, compressOutput } from "./outputCompress.js";

const lines = (...l: string[]) => l.join("\n");
const services = (n: number, row: (file: string, i: number) => string) =>
  Array.from({ length: n }, (_, i) => row(`src/services/service${i + 1}.ts`, i + 1));
const lineEndings = (n: number) =>
  services(n, (f) => `warning: in the working copy of '${f}', LF will be replaced by CRLF the next time Git touches it`);

test("git commands are recognised with their global options", () => {
  for (const cmd of [
    "git add -A",
    "git -C ../shop push -u origin main 2>&1",
    "git -c user.name=x --no-pager commit -m 'a; b | c'",
    "mkdir -p out && git pull --rebase",
    'git add . && git commit -q -m "one\n\ntwo" && git push 2>&1 | tail -3',
    "gt submit",
    "yadm checkout main",
  ]) {
    assert.equal(classifyCommand(cmd), "git", cmd);
  }
  assert.equal(classifyCommand("git --no-pager log -5 | cat"), "git-log");
  assert.equal(classifyCommand("git -C a diff HEAD~1 | head -200"), "git-diff");
  assert.equal(classifyCommand("git diff --name-only main"), "list");
  assert.equal(classifyCommand("git show --stat HEAD"), "git-diff");
  // Prints a file, and somebody may want to quote it exactly.
  assert.equal(classifyCommand("git show HEAD:src/a.ts"), null);
  assert.equal(classifyCommand("git log --oneline | grep fix"), null);
  assert.equal(classifyCommand("git diff > out.patch"), null);
});

test("line-ending warnings become one line that names the first files", () => {
  const { text, complete } = compressOutput("git add -A", lines(...lineEndings(12), ""));
  assert.equal(
    text,
    "warning: LF will be replaced by CRLF the next time Git touches 12 files (src/services/service1.ts, src/services/service2.ts, src/services/service3.ts, ...)"
  );
  assert.ok(complete);
  // Git before 2.38 says it in two lines.
  const old = services(4, (f) => `warning: CRLF will be replaced by LF in ${f}.\nThe file will have its original line endings in your working directory`);
  assert.match(compressOutput("git add -A", old.join("\n")).text, /^warning: CRLF will be replaced by LF the next time Git touches 4 files \(.*\)$/);
});

test("commit and push keep the result and every file name, without progress and advice", () => {
  const raw = lines(
    "[main 1a2b3c4] Add services",
    " 9 files changed, 80 insertions(+), 2 deletions(-)",
    ...services(8, (f) => ` create mode 100644 ${f}`),
    " delete mode 100644 old.ts",
    "Enumerating objects: 14, done.",
    "Counting objects:  50% (7/14)\rCounting objects: 100% (14/14), done.",
    "Delta compression using up to 8 threads",
    "Writing objects: 100% (9/9), 1.10 KiB | 1.10 MiB/s, done.",
    "Total 9 (delta 2), reused 0 (delta 0), pack-reused 0",
    "remote: Resolving deltas: 100% (2/2), completed with 2 local objects.",
    "remote: ",
    "remote: Create a pull request for 'cart' on GitHub by visiting:",
    "remote:      https://github.com/a/b/pull/new/cart",
    "To https://github.com/a/b.git",
    " * [new branch]      cart       -> cart",
    "branch 'cart' set up to track 'origin/cart'."
  );
  assert.equal(
    compressOutput('git commit -m "Add services" && git push -u origin cart', raw).text,
    lines(
      "[main 1a2b3c4] Add services",
      " 9 files changed, 80 insertions(+), 2 deletions(-)",
      " created src/services/: service1.ts service2.ts service3.ts service4.ts service5.ts service6.ts service7.ts service8.ts",
      " deleted old.ts",
      "remote: Create a pull request for 'cart' on GitHub by visiting:",
      "remote:      https://github.com/a/b/pull/new/cart",
      "To https://github.com/a/b.git",
      " * [new branch] cart -> cart",
      "branch 'cart' set up to track 'origin/cart'."
    )
  );
});

test("pull and fetch group files, branches and tags", () => {
  const pull = lines(
    "From https://github.com/a/b",
    "   ab293c0..14e4529  main           -> origin/main",
    " * [new branch]      feature/cart   -> origin/feature/cart",
    " * [new branch]      feature/orders -> origin/feature/orders",
    " * [new tag]         v1.0           -> v1.0",
    " * [new tag]         v1.1           -> v1.1",
    "Updating ab293c0..14e4529",
    "Fast-forward",
    " README.md                | 12 ++++++------",
    ...services(3, (f) => ` ${f} | 3 ++-`),
    " logo.png                 | Bin 0 -> 1234 bytes",
    " 5 files changed, 18 insertions(+), 6 deletions(-)"
  );
  assert.equal(
    compressOutput("git pull", pull).text,
    lines(
      "From https://github.com/a/b",
      "   ab293c0..14e4529 main -> origin/main",
      " * [new branch] origin/feature/: cart orders",
      " * [new tag] v1.0 v1.1",
      "Updating ab293c0..14e4529",
      "Fast-forward",
      " README.md 12 +-",
      " src/services/: service1.ts 3 +-, service2.ts 3 +-, service3.ts 3 +-",
      " logo.png                 | Bin 0 -> 1234 bytes",
      " 5 files changed, 18 insertions(+), 6 deletions(-)"
    )
  );
});

test("short status keeps the difference between staged and not staged", () => {
  const raw = lines(
    "## main...origin/main [ahead 1]",
    ...services(4, (f) => ` M ${f}`),
    "M  src/services/service9.ts",
    ' M "src/a file.ts"',
    "R  src/old.ts -> src/new.ts",
    "?? docs/a.md",
    "?? docs/b.md",
    ""
  );
  assert.equal(
    compressOutput("git status -sb", raw).text,
    lines(
      "## main...origin/main [ahead 1]",
      " M src/services/: service1.ts service2.ts service3.ts service4.ts",
      "M  src/services/service9.ts",
      ' M "src/a file.ts"',
      "R  src/old.ts -> src/new.ts",
      "?? docs/: a.md b.md"
    )
  );
  const first = compressOutput("git status --short", services(6, (f) => ` M ${f}`).join("\n")).text;
  assert.ok(first.startsWith(" M src/services/: "), "the space before M means: not staged");
});

test("stash pop prints a status, and it is shortened like one", () => {
  const raw = lines(
    "On branch main",
    "Changes not staged for commit:",
    '  (use "git add/rm <file>..." to update what will be committed)',
    '  (use "git restore <file>..." to discard changes in working directory)',
    ...services(3, (f) => `\tmodified:   ${f}`),
    "",
    'no changes added to commit (use "git add" and/or "git commit -a")',
    "Dropped refs/stash@{0} (eb68973b3e5d81bef262d36749315aaa432a38c7)"
  );
  assert.equal(
    compressOutput("git stash pop", raw).text,
    lines(
      "On branch main",
      "Not staged:",
      " modified: src/services/: service1.ts service2.ts service3.ts",
      "Dropped refs/stash@{0} (eb68973b3e5d81bef262d36749315aaa432a38c7)"
    )
  );
});

test("a hook's long output is cut, and its errors stay", () => {
  const hook = Array.from({ length: 300 }, (_, i) => (i === 150 ? "Error: totals differ" : `checked part ${i}`));
  const raw = lines(...hook, "trim trailing whitespace.................................................Passed", "[main 1a2b3c4] Add totals", " 1 file changed, 1 insertion(+)");
  const { text, complete } = compressOutput("git commit -m 'Add totals'", raw);
  assert.match(text, /\(90 lines left out\)\nError: totals differ\n\(91 lines left out\)/);
  assert.ok(text.endsWith("[main 1a2b3c4] Add totals\n 1 file changed, 1 insertion(+)"));
  assert.doesNotMatch(text, /Passed/);
  assert.equal(complete, false);
  // The branches somebody asked for are never cut.
  const many = Array.from({ length: 400 }, (_, i) => `  topic${i}`).join("\n");
  assert.match(compressOutput("git branch", many).text, /topic0 topic1 .* topic200 .* topic399/);
});

test("switching to a commit does not explain what a detached HEAD is", () => {
  const raw = lines(
    "Note: switching to 'HEAD~1'.",
    "",
    "You are in 'detached HEAD' state. You can look around, make experimental",
    "changes and commit them, and you can discard any commits you make in this",
    "state without impacting any branches by switching back to a branch.",
    "",
    "  git switch -c <new-branch-name>",
    "",
    "Turn off this advice by setting config variable advice.detachedHead to false",
    "",
    "HEAD is now at a8fbc5a First version"
  );
  assert.equal(compressOutput("git checkout HEAD~1", raw).text, "Note: switching to 'HEAD~1'.\nHEAD is now at a8fbc5a First version");
});

test("branches: padding goes, remote names are grouped, the current one stays marked", () => {
  const raw = lines(
    "* main",
    "  cart",
    "  orders",
    "  remotes/origin/HEAD -> origin/main",
    ...["cart", "orders", "users", "payments", "reports", "search", "checkout", "profile"].map((b) => `  remotes/origin/feature/${b}`)
  );
  assert.equal(
    compressOutput("git branch -a", raw).text,
    lines(
      "* main",
      "  cart orders",
      "  remotes/origin/HEAD -> origin/main",
      "  remotes/origin/feature/: cart orders users payments reports search checkout profile"
    )
  );
});

test("blame names each commit once and keeps the code exact", () => {
  const row = (hash: string, who: string, n: number, code: string) => `${hash} (${who.padEnd(12)} 2026-12-22 02:39:07 +0530 ${String(n).padStart(2)}) ${code}`;
  const raw = lines(
    row("^a8fbc5a", "Ann Lee", 8, "function add(a, b) {"),
    row("^a8fbc5a", "Ann Lee", 9, "  return a + b;"),
    row("48add0d4", "Bo", 10, "}"),
    row("48add0d4", "Bo", 11, "")
  );
  const { text } = compressOutput("git blame src/add.ts", raw);
  assert.equal(text, lines("^a8fbc5a Ann Lee 2026-12-22", " 8: function add(a, b) {", " 9:   return a + b;", "48add0d4 Bo 2026-12-22", " 10: }", " 11: ").trimEnd());
});

test("in a script, git's own lines are shortened and all others stay exact", () => {
  const code = ["export function add(a, b) {", "", "", "\treturn a + b;   ", "}", " M", " index 12..34", "hint: keep me"];
  const raw = lines(...lineEndings(9), ...code, ...services(5, (f) => ` M ${f}`), "origin\thttps://x.y/z.git (fetch)", "origin\thttps://x.y/z.git (push)", "");
  const { text, kind, complete } = compressOutput("git status -s; cat src/add.ts; git remote -v", raw);
  assert.equal(kind, "mixed");
  assert.ok(complete);
  assert.ok(text.includes(`\n${code.join("\n")}\n`), text);
  assert.ok(text.endsWith("\n M src/services/: service1.ts service2.ts service3.ts service4.ts service5.ts\norigin\thttps://x.y/z.git\n"));
  assert.equal(compressOutput("cat notes.txt; cat src/add.ts", raw).changed, false, "no git in the script");
});

test("a log with a patch keeps messages and patch, and loses only repeated headers", () => {
  const raw = lines(
    `commit ${"a1b2c3d4e5".repeat(4)} (HEAD -> main)`,
    "Author: A B <a@b.c>",
    "Date:   Fri Dec 18 09:01:00 2026 +0530",
    "",
    "    Subject",
    "",
    "    The reason.",
    "",
    "diff --git a/src/a.ts b/src/a.ts",
    "index dfcf51d..02dcf30 100644",
    "--- a/src/a.ts",
    "+++ b/src/a.ts",
    "@@ -1,4 +1,4 @@",
    "--- a/not a header",
    "+new",
    " ",
    " ",
    " same"
  );
  const { text, complete } = compressOutput("git log -p -1", raw);
  assert.equal(
    text,
    lines(
      "commit a1b2c3d4e (HEAD -> main) Fri Dec 18 09:01:00 2026 A B",
      "",
      "    Subject",
      "",
      "    The reason.",
      "",
      "diff --git a/src/a.ts b/src/a.ts",
      "@@ -1,4 +1,4 @@",
      "--- a/not a header",
      "+new",
      " ",
      " ",
      " same"
    )
  );
  assert.ok(complete);
});

test("the short log says where the messages are only when it dropped some", () => {
  const entry = (i: number, body = "") => `commit ${String(i).repeat(40)}\nAuthor: A B <a@b.c>\nDate:   Fri Dec 18 09:0${i}:00 2026 +0530\n\n    Subject ${i}\n${body}`;
  const plain = compressOutput("git log -4", [1, 2, 3, 4].map((i) => entry(i)).join("\n"));
  assert.equal(plain.text.split("\n")[3], "444444444 Fri Dec 18 09:04:00 2026 A B: Subject 4");
  assert.ok(plain.complete);
  assert.equal(compressOutput("git log -4", [1, 2, 3, 4].map((i) => entry(i, "\n    Why.\n")).join("\n")).complete, false);
});
