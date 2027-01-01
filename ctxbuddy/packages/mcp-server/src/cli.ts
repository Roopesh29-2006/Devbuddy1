#!/usr/bin/env node
// `run` starts for every test run, so each command loads its own code when it is called.
import path from "node:path";
import { isValidInitTarget, runInit, type InitTarget } from "./init.js";
import type { Period } from "./report.js";

function parseCompileArgs(argv: string[]): {
  repo: string;
  task: string;
  budget: number;
  json: boolean;
} {
  let repo = process.cwd();
  let task = "";
  let budget = 4000;
  let json = false;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if ((arg === "--repo" || arg === "-r") && argv[i + 1]) {
      repo = argv[++i];
    } else if ((arg === "--task" || arg === "-t") && argv[i + 1]) {
      task = argv[++i];
    } else if ((arg === "--budget" || arg === "-b") && argv[i + 1]) {
      budget = Number(argv[++i]) || 4000;
    } else if (arg === "--json") {
      json = true;
    }
  }

  return { repo: path.resolve(repo), task, budget, json };
}

function parseInitArgs(argv: string[]): {
  target?: InitTarget;
  dryRun: boolean;
  configPath?: string;
  installRuleRepoPath?: string;
  json: boolean;
  help: boolean;
} {
  let target: InitTarget | undefined;
  let dryRun = false;
  let configPath: string | undefined;
  let installRuleRepoPath: string | undefined;
  let json = false;
  let help = false;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if ((arg === "--target" || arg === "-t") && argv[i + 1]) {
      const val = argv[++i].toLowerCase();
      if (!isValidInitTarget(val)) {
        throw new Error(
          `Unknown --target "${val}". Expected: antigravity | claude | cursor | all`
        );
      }
      target = val;
    } else if (arg === "--dry-run") {
      dryRun = true;
    } else if (arg === "--config-path" && argv[i + 1]) {
      configPath = argv[++i];
    } else if (arg === "--install-rule") {
      const next = argv[i + 1];
      if (next && !next.startsWith("-")) {
        installRuleRepoPath = argv[++i];
      } else {
        installRuleRepoPath = process.cwd();
      }
    } else if (arg === "--json") {
      json = true;
    } else if (arg === "--help" || arg === "-h") {
      help = true;
    } else if (isValidInitTarget(arg.toLowerCase())) {
      target = arg.toLowerCase() as InitTarget; // "init claude" means --target claude
    } else {
      throw new Error(`init: unexpected argument ${arg}`);
    }
  }

  return { target, dryRun, configPath, installRuleRepoPath, json, help };
}

async function handleInitCommand(argv: string[]): Promise<void> {
  const parsed = parseInitArgs(argv);
  if (parsed.help) {
    console.log(
      [
        "Usage: ctx-compile init [options]",
        "",
        "Automatically registers the ctx-compile MCP server in AI coding agent configs.",
        "",
        "Options:",
        "  --target <antigravity|claude|cursor|all>  Client(s) to configure (default: all)",
        "  --config-path <path>                      Explicit config JSON file path",
        "  --install-rule [repoPath]                 Write .agents/rules/ctx-compile.md into repo",
        "  --dry-run                                 Preview changes without writing files",
        "  --json                                    Output structured JSON summary",
      ].join("\n")
    );
    return;
  }

  const summary = await runInit({
    target: parsed.target,
    dryRun: parsed.dryRun,
    configPath: parsed.configPath,
    installRuleRepoPath: parsed.installRuleRepoPath,
  });

  if (parsed.json) {
    console.log(JSON.stringify(summary, null, 2));
    return;
  }

  console.log(
    summary.dryRun
      ? "[ctx-compile init] Dry run — no files were modified:"
      : "[ctx-compile init] MCP server configured:"
  );
  console.log(`  Server entrypoint: ${summary.mcpServerDistPath}`);
  for (const res of summary.results) {
    const backupNote = res.backupPath ? ` (backup: ${res.backupPath})` : "";
    console.log(
      `  - ${res.target}: ${res.action} -> ${res.configPath}${backupNote}`
    );
  }
  if (summary.ruleResult) {
    console.log(
      `  - agent rule: ${summary.ruleResult.action} -> ${summary.ruleResult.rulePath}`
    );
    console.log(
      `  - GEMINI.md: updated -> ${summary.ruleResult.geminiMdPath}`
    );
  }
}

/** `ctx-compile setup`: prepare one project for Claude Code (MCP server, rules, subagents, hooks). */
async function handleSetupCommand(argv: string[]): Promise<void> {
  let repo = process.cwd();
  let dryRun = false;
  let hooks = true;
  let statusLine = true;
  let panel = true;
  let checkApp = false;
  for (const a of argv) {
    if (a === "--dry-run") dryRun = true;
    else if (a === "--no-hooks") hooks = false;
    else if (a === "--no-statusline") statusLine = false;
    else if (a === "--no-panel") panel = false;
    else if (a === "--check-app") checkApp = true;
    else if (!a.startsWith("-")) repo = a;
    else throw new Error(`setup: unexpected argument ${a}`);
  }
  if (checkApp && argv.some((a) => a.startsWith("-") && a !== "--check-app")) throw new Error("setup: --check-app stands alone");
  const { runCheckAppSetup, runSetup } = await import("./setup.js");
  const changes = checkApp ? await runCheckAppSetup(repo) : await runSetup(repo, { dryRun, hooks, statusLine, panel });
  console.log(`[ctx-compile setup] ${path.resolve(repo)}${dryRun ? " (dry run, nothing written)" : ""}`);
  for (const c of changes) {
    console.log(`  ${c.file}: ${c.action}`);
    for (const n of c.notes ?? []) console.log(`    check: ${n}`);
  }
  console.log("Open a new Claude Code chat in this folder and approve the ctx-compile server when asked.");
  console.log(`After your first chats: ctx-compile slim "${path.resolve(repo)}" shows which connectors and plugins it never uses.`);
}

/** `ctx-compile start-app` / `test-app`: run by DevBuddy in each copy of the project. */
async function handleAppCommand(verb: "start-app" | "test-app", argv: string[]): Promise<void> {
  const value = (name: string) => (argv.includes(name) ? argv[argv.indexOf(name) + 1] : undefined);
  const config = value("--config");
  if (!config) throw new Error(`${verb}: --config <devbuddy.yml> is needed`);
  const [{ runApp }, { readAppConfig }] = await Promise.all([import("./appRun.js"), import("./appConfig.js")]);
  process.exitCode = await runApp(verb, readAppConfig(config), path.resolve(value("--dir") ?? "."));
}

/** `ctx-compile filters`: the rules people wrote for the output of their own commands. */
async function handleFiltersCommand(argv: string[]): Promise<void> {
  const { checkFilters, trustFilters, tryFilters } = await import("./filtersCommand.js");
  const [verb, ...rest] = argv;
  if (verb === "try") {
    const command = rest.slice(rest[0] === "--" ? 1 : 0).join(" ");
    if (!command || process.stdin.isTTY) {
      throw new Error("filters try: give the command and send its output in, for example: npm run deploy 2>&1 | ctx-compile filters try -- npm run deploy");
    }
    const chunks: Buffer[] = [];
    for await (const chunk of process.stdin) chunks.push(chunk as Buffer);
    const { text, note } = await tryFilters(process.cwd(), command, Buffer.concat(chunks).toString("utf-8"));
    console.log(text.trimEnd());
    console.error(`[${note}]`);
    return;
  }
  const trust = verb === "trust" || verb === "untrust";
  const unknown = (trust ? rest : argv).find((a) => a.startsWith("-")) ?? (trust ? rest : argv)[1];
  if (unknown) throw new Error(`filters: unexpected argument ${unknown}`);
  if (trust) {
    console.log(await trustFilters(rest[0] ?? process.cwd(), verb === "trust"));
    return;
  }
  const { text, ok } = await checkFilters(verb ?? process.cwd());
  console.log(text);
  if (!ok) process.exitCode = 1;
}

/** `ctx-compile report`: tokens saved on command output and tokens used, from local logs. */
async function handleReportCommand(argv: string[]): Promise<void> {
  let repo = process.cwd();
  let days: number | undefined;
  let by: Period | "window" = "day";
  let json = false;
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === "--repo" && argv[i + 1]) repo = argv[++i];
    else if (argv[i] === "--days" && Number(argv[i + 1]) > 0) days = Number(argv[++i]);
    else if (argv[i] === "--by" && /^(?:day|week|month|window)$/.test(argv[i + 1] ?? "")) by = argv[++i] as Period | "window";
    else if (argv[i] === "--json") json = true;
    else throw new Error(`report: unexpected argument ${argv[i]}`);
  }
  const { formatReport, formatWindows, readReport, readWindows } = await import("./report.js");
  if (by === "window") {
    const windows = await readWindows(days ?? 2);
    console.log(json ? JSON.stringify(windows) : formatWindows(windows));
    return;
  }
  days ??= { day: 7, week: 28, month: 90 }[by];
  console.log(json ? JSON.stringify(await readReport(repo, days, { by })) : await formatReport(repo, days, undefined, by));
}

/** `ctx-compile audit`: what real chats spent their tokens on, and what CTXbuddy would have saved. */
async function handleAuditCommand(argv: string[]): Promise<void> {
  let repo = process.cwd();
  let days = 30;
  let json = false;
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === "--days" && Number(argv[i + 1]) > 0) days = Number(argv[++i]);
    else if (argv[i] === "--json") json = true;
    else if (!argv[i].startsWith("-")) repo = argv[i];
    else throw new Error(`audit: unexpected argument ${argv[i]}`);
  }
  const { audit, formatAudit, totals } = await import("./audit.js");
  const data = await audit(repo, days);
  console.log(json ? JSON.stringify({ ...data, total: totals(data.chats) }) : formatAudit(data));
}

/** `ctx-compile prove`: the same task with and without CTXbuddy, by the user's own Claude. */
async function handleProveCommand(argv: string[]): Promise<void> {
  const value: Record<string, string> = {};
  const flags = new Set<string>();
  let repo = process.cwd();
  for (let i = 0; i < argv.length; i++) {
    const name = /^--(task|check|commit|ref|runs|model|max-usd|claude)$/.exec(argv[i])?.[1];
    if (name && argv[i + 1]) value[name] = argv[++i];
    else if (/^--(?:yes|slim|json)$/.test(argv[i])) flags.add(argv[i]);
    else if (!argv[i].startsWith("-")) repo = path.resolve(argv[i]);
    else throw new Error(`prove: unexpected argument ${argv[i]}`);
  }
  const { formatProof, fromCommit, prove } = await import("./prove.js");
  const runs = Math.min(20, Math.max(1, Math.floor(Number(value.runs ?? 3)) || 3));
  const from = value.commit ? await fromCommit(repo, value.commit) : null;
  const task = value.task ?? from?.task;
  if (!task || !value.check) {
    throw new Error('prove: give a task and a check, for example --task "Add a --json flag to report" --check "npm test", or --commit <a commit with tests> --check "npm test"');
  }
  let off: import("./startup.js").StartupPart[] = [];
  if (flags.has("--slim")) {
    const { audit } = await import("./audit.js");
    off = (await audit(repo, 30)).parts.filter((p) => p.advice === "off");
  }
  const plan = [
    `Task: ${task.split("\n")[0]}`,
    `Check: ${value.check}${from ? ` (with ${from.hidden?.files.length} test file(s) from ${value.commit}, which Claude does not see)` : ""}`,
    `${runs} run(s) without and ${runs} with CTXbuddy${off.length ? `, and there ${off.length} unused connector(s) and plugin(s) switched off` : ""}, each in a fresh copy in the temp folder. Your project is not changed.`,
    "In these copies Claude may run commands without asking. The runs use your own Claude plan or credit.",
  ].join("\n");
  console.error(plan);
  if (!flags.has("--yes")) {
    console.error("\nNothing was started. Add --yes to start.");
    return;
  }
  const proof = await prove(repo, {
    task,
    check: value.check,
    hidden: from?.hidden,
    ref: value.ref ?? from?.ref ?? "HEAD",
    runs,
    claude: value.claude ?? "claude",
    model: value.model,
    maxUsd: Number(value["max-usd"]) || undefined,
    off,
    onStep: (text) => console.error(text),
  });
  console.log(flags.has("--json") ? JSON.stringify(proof, null, 2) : `\n${formatProof(proof)}`);
  if (proof.verdict === "WORSE RESULT" || proof.verdict === "COSTS MORE") process.exitCode = 1;
}

/** `ctx-compile slim`: switch off, in one project, the connectors and plugins it never uses. */
async function handleSlimCommand(argv: string[]): Promise<void> {
  let repo = process.cwd();
  let days = 30;
  let keep: string[] = [];
  const flags = new Set<string>();
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === "--days" && Number(argv[i + 1]) > 0) days = Number(argv[++i]);
    else if (argv[i] === "--keep" && argv[i + 1]) keep = argv[++i].split(",").map((k) => k.trim().toLowerCase());
    else if (/^--(?:apply|undo|more)$/.test(argv[i])) flags.add(argv[i]);
    else if (!argv[i].startsWith("-")) repo = argv[i];
    else throw new Error(`slim: unexpected argument ${argv[i]}`);
  }
  const root = path.resolve(repo);
  const { switchBackOn, switchedOff, switchOff } = await import("./startup.js");
  if (flags.has("--undo")) {
    console.log((await switchBackOn(root)) ? `Everything is on again in ${root}. Open a new chat.` : "Nothing was switched off here.");
    return;
  }
  const { audit, formatParts } = await import("./audit.js");
  const data = await audit(root, days);
  const earlier = await switchedOff(root);
  if (earlier) {
    const now = data.newestStarted > earlier.at ? data.newestFirst : 0;
    const n = (v: number) => v.toLocaleString("en-US");
    console.log(
      now
        ? `Measured: the first request of a chat was ${n(earlier.first)} tokens before and is ${n(now)} now, ${((100 * (earlier.first - now)) / earlier.first).toFixed(1)}% less (exact, from Claude Code's log).\n`
        : "Already switched off here. Open a new chat, send one message, and run this again to see the measured difference.\n"
    );
  }
  console.log(formatParts(data));
  const chosen = data.parts.filter((p) => (p.advice === "off" || (flags.has("--more") && p.advice === "off-too")) && !keep.includes(p.name.toLowerCase()));
  if (chosen.length === 0) return;
  if (!flags.has("--apply")) {
    console.log(`\nNothing was changed. To switch ${chosen.length} off in this project only: ctx-compile slim "${root}"${flags.has("--more") ? " --more" : ""} --apply   (--keep "Gmail,Vercel" leaves some on)`);
    return;
  }
  const os = await import("node:os");
  await switchOff(root, chosen, os.homedir(), data.newestFirst);
  console.log(`\nSwitched off in this project only: ${chosen.map((p) => p.name).join(", ")}.\nOpen a new chat to see it. Take it back with: ctx-compile slim "${root}" --undo`);
}

/** `ctx-compile approve`: the person's go-ahead for diagnose / prove_fix load runs (written to .perf/approval.json). */
async function handleApproveCommand(argv: string[]): Promise<void> {
  let repo = process.cwd();
  let hours = 8;
  const endpoints: string[] = [];
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if ((a === "--repo" || a === "-r") && argv[i + 1]) repo = argv[++i];
    else if (a === "--endpoint" && argv[i + 1]) endpoints.push(argv[++i]);
    else if (a === "--hours" && argv[i + 1]) hours = Number(argv[++i]);
    else throw new Error(`approve: unexpected argument ${a}`);
  }
  const { APPROVAL_FILE, writeApproval } = await import("./devbuddy.js");
  const approval = await writeApproval(path.resolve(repo), endpoints, hours);
  console.log(`[ctx-compile approve] ${APPROVAL_FILE}: ${approval.endpoints.join(", ")} until ${approval.expiresAt}`);
}

async function main(): Promise<void> {
  const argv = process.argv.slice(2);

  if (argv[0] === "init") {
    await handleInitCommand(argv.slice(1));
    return;
  }

  if (argv[0] === "approve") {
    await handleApproveCommand(argv.slice(1));
    return;
  }

  if (argv[0] === "safebuddy") {
    const { safebuddyCommand } = await import("./safebuddy/command.js");
    process.exitCode = await safebuddyCommand(argv.slice(1));
    return;
  }

  if (argv[0] === "setup") {
    await handleSetupCommand(argv.slice(1));
    return;
  }

  if (argv[0] === "doctor") {
    const repo = argv[1] ?? process.cwd();
    const { formatChecks, runDoctor } = await import("./doctor.js");
    const checks = await runDoctor(repo);
    console.log(formatChecks(repo, checks));
    if (checks.some((c) => c.state === "fail")) process.exitCode = 1;
    return;
  }

  if (argv[0] === "dashboard") {
    const folder = argv.slice(1).find((a) => !a.startsWith("--"));
    const { runDashboard } = await import("./dashboard.js");
    process.exitCode = await runDashboard(folder ?? process.cwd(), !argv.includes("--no-open"));
    return;
  }

  if (argv[0] === "start-app" || argv[0] === "test-app") {
    await handleAppCommand(argv[0], argv.slice(1));
    return;
  }

  if (argv[0] === "report") {
    await handleReportCommand(argv.slice(1));
    return;
  }

  if (argv[0] === "audit") {
    await handleAuditCommand(argv.slice(1));
    return;
  }

  if (argv[0] === "prove") {
    await handleProveCommand(argv.slice(1));
    return;
  }

  if (argv[0] === "slim") {
    await handleSlimCommand(argv.slice(1));
    return;
  }

  if (argv[0] === "statusline") {
    const { runStatusLine } = await import("./statusline.js");
    await runStatusLine(argv.slice(1));
    return;
  }

  if (argv[0] === "filters") {
    await handleFiltersCommand(argv.slice(1));
    return;
  }

  if (argv[0] === "run") {
    const tail = argv[1] === "--tail" ? Number(argv[2]) || undefined : undefined;
    const rest = argv.slice(argv[1] === "--tail" ? 3 : 1);
    const { runCommand } = await import("./runCommand.js");
    process.exitCode = await runCommand(rest.slice(rest[0] === "--" ? 1 : 0).join(" "), tail);
    return;
  }

  const { repo, task, budget, json } = parseCompileArgs(argv);
  if (!task) {
    console.error(
      [
        "Usage:",
        '  ctx-compile --repo <path> --task "<coding task>" [--budget 4000] [--json]',
        "  ctx-compile setup [project folder] [--dry-run] [--no-hooks] [--no-statusline] [--no-panel]",
        "  ctx-compile setup [project folder] --check-app       (only what \"check my app\" needs)",
        "  ctx-compile doctor [project folder]",
        "  ctx-compile dashboard [project folder] [--no-open]",
        "  ctx-compile report [--repo <path>] [--days 7] [--by day|week|month|window] [--json]",
        "  ctx-compile audit [project folder] [--days 30] [--json]",
        '  ctx-compile prove [project folder] (--task "<task>" | --commit <commit with tests>) --check "<command>" [--runs 3] [--slim] [--yes]',
        "  ctx-compile slim [project folder] [--more] [--keep <names>] [--apply | --undo]",
        "  ctx-compile run -- <test, build or lint command>",
        "  ctx-compile statusline [--show model,context,...]   (called by Claude Code)",
        "  ctx-compile filters [trust|untrust] [project folder]",
        "  <command> 2>&1 | ctx-compile filters try -- <command>",
        "  ctx-compile init [--target antigravity|claude|cursor|all] [--dry-run] [--config-path <path>]",
        "  ctx-compile safebuddy [map|approve|code] [project folder] [--ref <branch>] [--hours 8]",
        "  ctx-compile safebuddy site <website address>",
        "  ctx-compile safebuddy sarif [project folder] [--out <file>]",
        '  ctx-compile safebuddy accept <hole id> --because "<reason>" [project folder]',
        '  ctx-compile approve [--repo <path>] --endpoint "<METHOD> <path>|*" [--endpoint ...] [--hours 8]',
      ].join("\n")
    );
    process.exit(1);
  }

  const { ContextCompiler } = await import("@ctx-compile/compiler");
  const compiler = new ContextCompiler();
  const result = await compiler.compile(repo, {
    task,
    tokenBudget: budget,
  });

  if (json) {
    console.log(JSON.stringify(result, null, 2));
    return;
  }

  console.log(result.formattedPacket);
  console.log("\n---");
  console.log(
    `Compiled ${result.items.length} symbols in ${result.compileTimeMs}ms | ` +
      `Used ${result.usedTokens} tok vs ${result.rawBaselineTokens} raw tok ` +
      `(saved ${result.tokensSaved} tok / ${result.savingsPercent}%) | ` +
      `Complexity: ${result.metrics.complexityScore} (${result.metrics.recommendedModelTier})`
  );
}

main().catch((err) => {
  console.error(err instanceof Error ? err.message : err);
  process.exit(1);
});
