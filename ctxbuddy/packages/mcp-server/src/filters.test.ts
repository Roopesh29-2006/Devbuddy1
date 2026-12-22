import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import test, { after } from "node:test";
import { filterFiles, ownFilters, parseFilters, PROJECT_FILE, setTrust } from "./filters.js";
import { checkFilters, trustFilters, tryFilters } from "./filtersCommand.js";
import { runDoctor } from "./doctor.js";
import { handleHook } from "./hookLogic.js";
import { readReport } from "./report.js";
import { isWrappable } from "./runCommand.js";
import { runSetup } from "./setup.js";
import { wrapCommand } from "./wrapScript.js";

const dist = path.dirname(fileURLToPath(import.meta.url));
const tmp = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-filters-"));
after(() => fs.rm(tmp, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 }));

/** A repository with the given filter files, and a home folder of its own. */
async function setUp(name: string, files: { project?: string; user?: string }) {
  const root = path.join(tmp, name);
  const home = path.join(root, "home");
  const repo = path.join(root, "repo");
  await fs.mkdir(home, { recursive: true });
  await fs.mkdir(path.join(repo, ".git"), { recursive: true });
  await fs.mkdir(path.join(repo, "src", "app"), { recursive: true });
  process.env.CTX_COMPILE_HOME = home;
  if (files.user) await fs.writeFile(path.join(home, "filters.yml"), files.user);
  if (files.project) await fs.writeFile(path.join(repo, PROJECT_FILE), files.project);
  return { home, repo, inside: path.join(repo, "src", "app") };
}

const names = async (dir: string) => (await ownFilters(dir)).map((f) => `${f.name}:${f.command.source}`);
const problems = async (dir: string) => (await Promise.all(filterFiles(dir).map(parseFilters))).flatMap((p) => p.problems);

test("a project's file counts only while the user trusts exactly that text", async () => {
  const { repo, inside } = await setUp("trust", {
    project: "filters:\n  deploy: { command: '^project', drop: x }\n  extra: { command: '^extra' }\n",
    user: "filters:\n  deploy: { command: '^mine', drop: y }\n",
  });
  assert.deepEqual(await names(inside), ["deploy:^mine"]);
  const shown = await trustFilters(inside, true);
  assert.match(shown, /command: '\^project'/, "the person sees what they allow");
  assert.deepEqual(await names(inside), ["deploy:^project", "extra:^extra", "deploy:^mine"], "the project's come first");
  assert.deepEqual(await names(tmp), ["deploy:^mine"], "another folder");

  await fs.appendFile(path.join(repo, PROJECT_FILE), "  more: { command: '^more' }\n");
  assert.deepEqual(await names(inside), ["deploy:^mine"], "changed, so off again");
  await trustFilters(repo, true);
  assert.equal((await names(inside)).length, 4);
  await trustFilters(repo, false);
  assert.deepEqual(await names(inside), ["deploy:^mine"]);
});

test("the search for a project's file stops at the top of its repository", async () => {
  const { repo, inside } = await setUp("nested", { project: "filters: {}\n" });
  const inner = path.join(inside, "vendored");
  await fs.mkdir(path.join(inner, ".git"), { recursive: true });
  assert.equal(filterFiles(inside)[0].file, path.join(repo, PROJECT_FILE));
  assert.deepEqual(filterFiles(inner), []);
});

test("a mistake switches off only its own filter and is explained", async () => {
  const { repo } = await setUp("mistakes", {
    user: [
      "filters:",
      "  good: { command: '^good', drop: '^a', max_line: 80 }",
      "  typo: { command: '^x', dorp: '^a' }",
      "  bad: { command: '^x', drop: ['ok', '('] }",
      '  quotes: { command: "^x\\b" }',
      "  empty: { drop: '^a' }",
      "  number: { command: '^x', tail: 0 }",
      "  flag: { command: '^x', raw: 'yes' }",
      "  pair: { command: '^x', replace: '^a' }",
      "  list: [1]",
      "",
    ].join("\n"),
  });
  assert.deepEqual(await names(repo), ["good:^good"]);
  const all = await problems(repo);
  const expected = [
    /^typo: "dorp" is not a field; there are command, except, /,
    /^bad: drop: Invalid regular expression: \/\(\/: Unterminated group$/,
    /^quotes: command: must be in single quotes/,
    /^empty: needs a command pattern$/,
    /^number: tail: must be a whole number above 0$/,
    /^flag: raw: must be true or false$/,
    /^pair: replace: needs entries with pattern, with$/,
    /^list: needs fields such as command and drop$/,
  ];
  assert.equal(all.length, expected.length, all.join("\n"));
  expected.forEach((re, i) => assert.match(all[i], re));
  const { ok, text } = await checkFilters(repo);
  assert.equal(ok, false);
  assert.match(text, /PROBLEM typo/);

  for (const [user, problem] of [
    ["filters: [", /./],
    ["deploy: { command: '^x' }", /has no "filters:"/],
    ["", /has no "filters:"/],
    ['filters:\n  a: { command: "\\d" }', /escape/i],
  ] as Array<[string, RegExp]>) {
    const broken = await setUp("broken", { user: user || " " });
    assert.deepEqual(await names(broken.repo), []);
    assert.match((await problems(broken.repo))[0], problem);
  }
});

test("a filter named like a built-in one changes only what it gives", async () => {
  const { repo } = await setUp("built-in", { user: "filters:\n  terraform: { empty: done }\n  docker: { command: '^dk ' }\n" });
  const [terraform, docker] = await ownFilters(repo);
  assert.equal(terraform.empty, "done");
  assert.ok(terraform.command.test("terraform apply") && terraform.drop?.length && !terraform.tests);
  assert.ok(docker.command.test("dk up") && docker.quiet);
});

test("Claude reads the output through the user's filters", async () => {
  const { repo, inside } = await setUp("hook", {
    user: [
      "filters:",
      "  deploy:",
      "    command: '/^npm run DEPLOY\\b/i'",
      "    drop: '^uploading '",
      "    replace: [{ pattern: 'https://(\\w+)\\.internal', with: '$1' }]",
      "    quiet: true",
      "  tests as they are: { command: '^npm run test:raw', raw: true }",
      "",
    ].join("\n"),
  });
  const after = async (command: string, stdout: string) => {
    const out = await handleHook({ hook_event_name: "PostToolUse", cwd: inside, tool_input: { command }, tool_response: { stdout } });
    return (out?.hookSpecificOutput as { updatedToolOutput: { stdout: string } } | undefined)?.updatedToolOutput.stdout;
  };
  const uploads = Array.from({ length: 20 }, (_, i) => `uploading ${i}.js`).join("\n");
  assert.equal(await after("npm run deploy", `${uploads}\nlive: https://a.internal https://b.internal`), "live: a b");
  assert.equal(await after("npm run deploy && cat notes.md", uploads), undefined);
  assert.equal(await after("npm run test:raw", "  ✓ adds\n".repeat(80)), undefined);
  // Read again from the kept copy, without the YAML parser.
  assert.equal((await fs.readdir(path.join(process.env.CTX_COMPILE_HOME as string, "cache"))).length, 1);
  assert.deepEqual(await names(repo), ["deploy:^npm run DEPLOY\\b", "tests as they are:^npm run test:raw"]);
});

test("only the user's own file can widen what `run` accepts", async () => {
  const wrap = "filters:\n  deploy: { command: '^npm run deploy$', drop: '^uploading', wrap: true }\n";
  const { repo } = await setUp("wrap", { user: `${wrap}  plain: { command: '^npm run lint', raw: true }\n` });
  const own = await ownFilters(repo);
  assert.match(wrapCommand("cd app && npm run deploy", "Bash", own) ?? "", /^cd app && node ".*cli\.js" run -- npm run deploy$/);
  assert.match(wrapCommand("npm run deploy", "PowerShell", own) ?? "", /run -- npm run deploy$/);
  assert.ok(isWrappable("CI=1 npm run deploy 2>&1", own));
  for (const cmd of ["npm run deploy; rm x", "npm run deploy $(x)", "npm run deploy2", "npm run lint"]) assert.equal(isWrappable(cmd, own), false, cmd);
  assert.equal(isWrappable("npm run deploy"), false);
  assert.ok(isWrappable("gh pr checks 12") && !isWrappable("gh pr checks 12 --watch") && !isWrappable("gh pr checks 12 --web"));

  const project = await setUp("wrap-project", { project: wrap });
  await trustFilters(project.repo, true);
  assert.deepEqual(await names(project.repo), []);
  assert.match((await problems(project.repo))[0], /wrap is only for your own file/);
});

test("the project's filter comes first, but `wrap` and `raw` in the user's file still count", async () => {
  const { repo } = await setUp("both", {
    project: "filters:\n  deploy: { command: '.', drop: '^project' }\n",
    user: "filters:\n  deploy: { command: '^npm run deploy$', drop: '^mine', wrap: true }\n  notes: { command: '^npm run notes', raw: true }\n",
  });
  await trustFilters(repo, true);
  const shown = async (command: string) => {
    const out = await handleHook({ hook_event_name: "PostToolUse", cwd: repo, tool_input: { command }, tool_response: { stdout: `${"project\n".repeat(80)}mine\nlive` } });
    return (out?.hookSpecificOutput as { updatedToolOutput: { stdout: string } } | undefined)?.updatedToolOutput.stdout.split("\n[")[0];
  };
  assert.equal(await shown("npm run deploy"), "mine\nlive");
  assert.equal(await shown("npm run notes"), undefined);
  const own = await ownFilters(repo);
  assert.ok(isWrappable("npm run deploy", own));
  assert.equal(isWrappable("npm run other", own), false, "the project's pattern does not widen what `run` accepts");
});

test("filters: list, tests, trust and try on the command line", async () => {
  const { home, repo } = await setUp("cli", {
    project: "filters:\n  a: { command: '^a' } # \u001b[2K\u202e hidden\n",
    user: "filters:\n  deploy:\n    command: '^npm run deploy'\n    drop: '^up'\n    tests: [{ input: \"up\\nlive\", expect: live }, { input: up, expect: live }]\n",
  });
  const cli = (args: string[], input = "") =>
    spawnSync(process.execPath, [path.join(dist, "cli.js"), "filters", ...args], { cwd: repo, input, encoding: "utf-8", env: { ...process.env, CTX_COMPILE_HOME: home } });
  const list = cli([]);
  assert.equal(list.status, 1);
  assert.match(list.stdout, /NOT TRUSTED and so not used/);
  assert.match(list.stdout, /deploy: \^npm run deploy \(1 of 2 tests FAILED\)\n +expected:\n +live\n +got:\n +\(no other output\)/);
  const trusted = cli(["trust"]);
  assert.equal(trusted.status, 0, trusted.stderr);
  assert.match(trusted.stdout, /# \ufffd\[2K\ufffd hidden/, "control characters are made visible");
  assert.match(cli([]).stdout, /project, trusted/);
  assert.equal(cli(["untrust", repo]).status, 0);
  const tried = cli(["try", "--", "npm", "run", "deploy"], `${"up\n".repeat(50)}live\n`);
  assert.deepEqual([tried.stdout, tried.status], ["live\n", 0]);
  assert.match(tried.stderr, /\[deploy: \d+ -> 1 tokens, and one line that says where/);
  assert.match(cli(["--x"]).stderr, /unexpected argument --x/);

  const fresh = await setUp("fresh", {});
  const { text, ok } = await checkFilters(fresh.repo);
  assert.ok(ok);
  // The example that is shown has to work.
  const example = text.slice(text.indexOf("filters:\n"), text.indexOf("\n\nBuilt in:"));
  await fs.writeFile(path.join(fresh.home, "filters.yml"), example);
  assert.match((await checkFilters(fresh.repo)).text, /deploy: \^npm run deploy\\b \(1 test passed\)/);
  assert.equal((await tryFilters(fresh.repo, "npm run deploy", "uploading a\nlive")).text, "live");
});

test("trying a filter says when a mistake switched it off", async () => {
  const { repo } = await setUp("mistake", { project: "filters:\n  release: { command: '^npm run release', drop: '^up', wrap: true }\n" });
  const { text, note } = await tryFilters(repo, "npm run release", "up a\nlive");
  assert.equal(text, "up a\nlive");
  assert.match(note, /^Not changed: no rule makes this output shorter\. Switched off because of a mistake: release: wrap is only for your own file/);
});

test("a failing command of the user's own is shortened by `run`, and keeps its exit code", async () => {
  const { home, repo } = await setUp("run", {
    user: "filters:\n  deploy: { command: '^node deploy\\.js$', drop: '^uploading', wrap: true, quiet: true }\n",
  });
  await fs.writeFile(path.join(repo, "deploy.js"), 'for (let i = 0; i < 50; i++) console.log("uploading", i);\nconsole.error("no space left");\nprocess.exit(3);\n');
  const r = spawnSync(process.execPath, [path.join(dist, "cli.js"), "run", "--", "node", "deploy.js"], {
    cwd: repo,
    encoding: "utf-8",
    env: { ...process.env, CTX_COMPILE_HOME: home },
  });
  assert.deepEqual([r.status, r.stdout], [3, "no space left\n"]);
});

test("trust is kept for every project", async () => {
  const { repo } = await setUp("many", { project: "filters: { a: { command: '^a' } }\n" });
  const other = path.join(tmp, "many", "other");
  await fs.mkdir(other);
  await fs.writeFile(path.join(other, PROJECT_FILE), "filters: { b: { command: '^b' } }\n");
  await setTrust(filterFiles(repo)[0], true);
  await setTrust(filterFiles(other)[0], true);
  assert.deepEqual([await names(repo), await names(other)], [["a:^a"], ["b:^b"]]);
});

test("the report counts what the user's own filters would have removed", async () => {
  const { repo } = await setUp("report", { user: "filters:\n  deploy: { command: '^npm run deploy', drop: '^uploading ' }\n" });
  const logDir = path.join(tmp, "report", "logs");
  await fs.mkdir(logDir, { recursive: true });
  const at = new Date().toISOString();
  const output = `${Array.from({ length: 60 }, (_, i) => `uploading assets/image-${i}.png (24 kB)`).join("\n")}\ndeployed to https://example.test`;
  const message = (role: string, content: object[]) => JSON.stringify({ timestamp: at, sessionId: "s1", message: { role, content } });
  await fs.writeFile(
    path.join(logDir, "s1.jsonl"),
    [
      message("assistant", [{ type: "tool_use", id: "t1", name: "Bash", input: { command: "npm run deploy" } }]),
      message("user", [{ type: "tool_result", tool_use_id: "t1", content: output }]),
    ].join("\n")
  );
  const missed = async () => (await readReport(repo, 1, { logDir })).missed.map((m) => [m.kind, m.runs]);
  assert.deepEqual(await missed(), [["deploy", 1]]);
  await fs.rm(path.join(process.env.CTX_COMPILE_HOME!, "filters.yml"));
  assert.deepEqual(await missed(), [], "no rule of ours knows this command");
});

test("doctor checks the filter files and the status line", async () => {
  const { home, repo } = await setUp("doctor", { project: "filters:\n  deploy: { command: '^npm run deploy', drop: '^uploading ' }\n" });
  const check = async (...names: string[]) => {
    const checks = await runDoctor(repo, { home });
    return names.map((n) => checks.find((c) => c.name === n)).map((c) => c && `${c.state}: ${c.detail}`);
  };
  assert.deepEqual(await check("Output filters", "Status line", "Hooks allowed"), [
    `warn: ${path.join(repo, PROJECT_FILE)}: the project's file is not trusted, so it is not used`,
    "warn: none",
    undefined,
  ]);

  await trustFilters(repo, true);
  await runSetup(repo, { home });
  assert.deepEqual(await check("Output filters", "Status line"), [`ok: ${path.join(repo, PROJECT_FILE)}`, "ok: installed (for Claude Code in a terminal)"]);

  await fs.writeFile(path.join(repo, PROJECT_FILE), "filters:\n  deploy: { command: '(' }\n");
  await fs.mkdir(path.join(home, ".claude"), { recursive: true });
  await fs.writeFile(path.join(home, ".claude", "settings.json"), '{"statusLine": {"type": "command", "command": "mine"}, "disableAllHooks": true}');
  await runSetup(repo, { home });
  const [filters, line, hooks] = await check("Output filters", "Status line", "Hooks allowed");
  assert.match(filters ?? "", /^warn: problems in /);
  assert.equal(line, "ok: your own");
  assert.match(hooks ?? "", /^warn: "disableAllHooks" is set/);
});
