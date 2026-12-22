import assert from "node:assert/strict";
import test from "node:test";
import { classifyCommand, compressOutput } from "./outputCompress.js";

const lines = (...l: string[]) => l.join("\n");

test("a pull request keeps what people wrote, without empty fields, comments and badges", () => {
  const raw = lines(
    "title:\tAdd the cart",
    "state:\tOPEN",
    "author:\tann",
    "labels:\t",
    "assignees:\t",
    "reviewers:\tbo (Approved)",
    "projects:\t",
    "milestone:\t",
    "number:\t12",
    "url:\thttps://github.com/a/b/pull/12",
    "auto-merge:\tdisabled",
    "--",
    "<!-- Please read the guide before you open a pull request.",
    "It has three pages. -->",
    "[![Build](https://ci.example.com/badge.svg)](https://ci.example.com)",
    "",
    "",
    "Adds the cart. <!-- internal --> Closes #7.",
    "```html",
    "<!-- this comment is part of the example -->",
    "<img src=x>",
    "```",
    "<details>",
    "More text",
    "</details>"
  );
  const { text, complete } = compressOutput("gh pr view 12", raw);
  assert.equal(
    text,
    lines(
      "title:\tAdd the cart",
      "state:\tOPEN",
      "author:\tann",
      "reviewers:\tbo (Approved)",
      "number:\t12",
      "url:\thttps://github.com/a/b/pull/12",
      "--",
      "",
      "Adds the cart.  Closes #7.",
      "```html",
      "<!-- this comment is part of the example -->",
      "<img src=x>",
      "```",
      "More text"
    )
  );
  assert.equal(complete, false, "somebody may want the comments");
});

test("checks: passed ones by name, everything else in full", () => {
  const link = (n: number) => `https://github.com/a/b/actions/runs/12345678/job/${n}`;
  const raw = lines(
    ...["build", "lint", "types", "unit tests"].map((n, i) => `${n}\tpass\t1m2${i}s\t${link(i)}\t`),
    `e2e tests\tfail\t4m2s\t${link(8)}\t3 failures`,
    `deploy\tpending\t0\t${link(9)}\t`,
    `docs\tskipping\t0\t${link(10)}\t`
  );
  assert.equal(
    compressOutput("gh pr checks 12", raw).text,
    lines(`e2e tests\tfail\t4m2s\t${link(8)}\t3 failures`, `deploy\tpending\t0\t${link(9)}`, "pass (4): build, lint, types, unit tests", "skipping (1): docs")
  );
});

test("a run shows its failed steps, and a watched run only its last state", () => {
  const steps = ["Set up job", "Checkout", "Set up Node", "Install packages", "Build", "Cache", "Upload", "Lint", "Check types"].map((s) => `  ✓ ${s}`);
  const report = lines("X main CI · 99", "Triggered via push about 1 hour ago", "", "JOBS", "X test in 1m12s (ID 111)", ...steps, "  X Run npm test", "  - Post Checkout", "", "ANNOTATIONS", "X Process completed with exit code 1.", "test: .github#12");
  const run = compressOutput("gh run view 99", report).text;
  assert.equal(run, lines("X main CI · 99", "Triggered via push about 1 hour ago", "", "JOBS", "X test in 1m12s (ID 111)", "  X Run npm test", "", "ANNOTATIONS", "X Process completed with exit code 1.", "test: .github#12"));
  const watch = lines("Refreshing run status every 3 seconds. Press Ctrl+C to quit.", "", "* main CI · 99", "JOBS", "* test (ID 111)", "", "Refreshing run status every 3 seconds. Press Ctrl+C to quit.", "", report);
  assert.equal(compressOutput("gh run watch 99", watch).text, run);
});

test("a job's log names each step once, without times, and keeps the failure", () => {
  const at = (s: number) => `2026-12-22T10:00:${String(s).padStart(2, "0")}.1234567Z`;
  const row = (step: string, s: number, text: string) => `test\t${step}\t${at(s)} ${text}`;
  const raw = lines(
    `test\tSet up job\t\uFEFF${at(0)} Runner name: 'x'`,
    row("Run npm test", 1, "##[group]Run npm test"),
    row("Run npm test", 1, "##[endgroup]"),
    ...Array.from({ length: 30 }, (_, i) => row("Run npm test", 2, `ok ${i + 1} - case number ${i + 1}`)),
    row("Run npm test", 3, "not ok 31 - adds"),
    row("Run npm test", 3, "  error: '2 !== 3'"),
    row("Run npm test", 4, "##[error]Process completed with exit code 1.")
  );
  assert.equal(
    compressOutput("gh run view 99 --log-failed", raw).text,
    lines(
      "== test / Set up job",
      "Runner name: 'x'",
      "== test / Run npm test",
      "##[group]Run npm test",
      "not ok 31 - adds",
      "  error: '2 !== 3'",
      "##[error]Process completed with exit code 1."
    )
  );
});

test("API answers lose links to other API pages; long numbers and chosen fields stay exact", () => {
  const item = (i: number) => ({
    id: i,
    node_id: `MDU6SXNzdWU${i}`,
    html_url: `https://github.com/a/b/issues/${i}`,
    comments_url: `https://api.github.com/repos/a/b/issues/${i}/comments`,
    url: `https://api.github.com/repos/a/b/issues/${i}`,
    labels_url: `https://api.github.com/repos/a/b/issues/${i}/labels{/name}`,
    homepage_url: "https://shop.example.com",
    title: `Issue: number, ${i} {x}`,
    user: { login: "ann", avatar_url: "https://avatars.githubusercontent.com/u/1", site_admin: false },
  });
  const raw = JSON.stringify([1, 2, 3].map(item), null, 2);
  const { text, complete } = compressOutput("gh api repos/a/b/issues", raw);
  assert.deepEqual(
    JSON.parse(text)[1],
    {
      id: 2,
      html_url: "https://github.com/a/b/issues/2",
      url: "https://api.github.com/repos/a/b/issues/2",
      homepage_url: "https://shop.example.com",
      title: "Issue: number, 2 {x}",
      user: { login: "ann" },
    }
  );
  assert.equal(complete, false);

  const big = JSON.stringify({ a: "x: y,  z", b: [1.5, -2e3, null], pad: "p".repeat(200) }, null, 4).replace("1.5", "12345678901234567890");
  const ids = compressOutput("gh api graphql", big);
  assert.ok(ids.text.startsWith('{"a":"x: y,  z","b":[12345678901234567890,-2000,null]'), ids.text);
  assert.ok(ids.complete);
  assert.ok(compressOutput("gh api x --jq '.[0]'", JSON.stringify(item(1), null, 2)).text.includes("node_id"));
});

test("JSON from other tools loses only its layout, and a printed file stays as it is", () => {
  const raw = JSON.stringify([{ Id: "sha256:1", State: { Status: "running", Pid: 12 }, Env: ["A=1", "B= 2"] }], null, 4) + "\n" + " ".repeat(200);
  const { text, complete } = compressOutput("docker inspect shop", raw);
  assert.equal(text, '[{"Id":"sha256:1","State":{"Status":"running","Pid":12},"Env":["A=1","B= 2"]}]');
  assert.ok(complete);
  assert.equal(classifyCommand("kubectl get pods -o json"), "json");
  assert.equal(classifyCommand("kubectl get pods -o jsonpath='{.items}'"), null);
  assert.equal(compressOutput("cat package.json", raw).changed, false);
  assert.equal(compressOutput("aws s3 ls", "2026-12-22 a.txt\n".repeat(30)).changed, false, "not JSON");
});
