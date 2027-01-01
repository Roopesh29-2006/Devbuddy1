/** One full check: map, access table, attacks, results. */
import { spawnSync } from "node:child_process";
import path from "node:path";
import type { ContextCompiler } from "@ctx-compile/compiler";
import type { AccessRow, SecurityFinding, SecurityReport } from "@ctx-compile/contract";
import { copyAt } from "../proofBase.js";
import { accessTable, keepLevels, toAccessRow, type Row } from "./access.js";
import { ACCESS_CHECKS } from "./checks/access.js";
import { findingOf, type Check } from "./checks/check.js";
import { MONEY_CHECKS } from "./checks/money.js";
import { WEBHOOK_CHECKS } from "./checks/webhooks.js";
import { lookAtCode, type CodeLook } from "./code/look.js";
import type { SafeConfig } from "./config.js";
import { dataFindings } from "./data/stored.js";
import { atOnce } from "./pool.js";
import { settingsFindings } from "./site/app.js";
import { findPages } from "./surface.js";
import { TestApp } from "./testApp.js";
import { World } from "./world.js";

export const CHECKS: Check[] = [...ACCESS_CHECKS, ...MONEY_CHECKS, ...WEBHOOK_CHECKS];

/** Said in every report until these attacks exist, so that a clean table is not read as "everything is safe". */
export const NOT_COVERED = [
  "input: SQL injection, XSS, wrong or very long values, uploads, reading files, calling internal addresses",
  "accounts: CSRF, rate limits, sessions after logout, how passwords are stored",
  "HTTPS on the real address: `safebuddy site <address>` looks at that",
  "money: coupons used twice, refunds, stock, and two orders at the same moment",
];

const ORDER = ["GET", "POST", "PATCH", "PUT", "DELETE"];
type Say = (line: string) => void;

export function commitOf(repoPath: string, ref = "HEAD"): string {
  const r = spawnSync("git", ["rev-parse", "--verify", "--quiet", "--end-of-options", `${ref}^{commit}`], { cwd: repoPath, encoding: "utf-8", windowsHide: true });
  if (r.status !== 0) throw new Error(`${repoPath} has no commit "${ref}". SafeBuddy works on a copy made by Git, so commit the project first.`);
  return r.stdout.trim();
}

/** Opens the app at `commit` in a temporary copy; `use` gets it with everybody logged in. */
export async function withApp<T>(
  o: { repoPath: string; commit: string; cfg: SafeConfig; compiler: ContextCompiler; say: Say; data?: string },
  use: (world: World) => Promise<T>
): Promise<T> {
  const copy = copyAt(o.repoPath, o.commit);
  try {
    const dir = path.join(copy.cwd, path.relative(o.repoPath, o.cfg.app.appDir));
    const app = await TestApp.open(o.cfg, dir, o.say, o.data);
    try {
      const { pages, notes } = await findPages(o.compiler, o.cfg, dir, copy.cwd, app.env());
      if (pages.length === 0) throw new Error("No pages were found in the code.");
      o.say(`${pages.length} pages found at commit ${o.commit.slice(0, 7)}`);
      const world = new World(o.cfg, app, accessTable(o.cfg, pages), notes);
      await world.open();
      return await use(world);
    } finally {
      await app.close();
    }
  } finally {
    copy.remove();
  }
}

export async function attackAll(world: World, say: Say, only: (check: Check, row: Row) => boolean = () => true): Promise<SecurityFinding[]> {
  const rows = [...world.rows].sort((x, y) => ORDER.indexOf(x.page.method) - ORDER.indexOf(y.page.method));
  const out: SecurityFinding[] = [];
  for (const check of CHECKS) {
    const mine = rows.filter((r) => check.applies(r, world) && only(check, r));
    if (mine.length === 0) continue;
    // The attacks before this one changed and deleted things.
    if (out.length > 0) await world.reset();
    const failed = (f: SecurityFinding) => f.result === "NOT CHECKED" && /status 5\d\d/.test(f.reason);
    const attack = async (row: Row) => findingOf(check, row, await check.run(world, row).catch((e: Error) => ({ result: "NOT CHECKED" as const, reason: e.message })));
    const reads = mine.filter((r) => r.page.method === "GET");
    const found = await atOnce(reads, attack);
    // Pages that write when they are opened can fail beside others, so these get a second look on their own.
    for (const [i, f] of found.entries()) if (failed(f)) found[i] = await attack(reads[i]);
    out.push(...found);
    for (const row of mine) if (row.page.method !== "GET") out.push(await attack(row));
    const holes = out.filter((f) => f.check === check.id && f.result === "HOLE PROVEN").length;
    say(`${check.title}: ${mine.length} pages, ${holes} proven holes`);
  }
  return out;
}

export function newRunId(kind: string, now = new Date()): string {
  return `${kind}-${now.toISOString().replace(/[-:]/g, "").replace(/\..*$/, "")}`;
}

export async function runCheck(o: {
  repoPath: string;
  cfg: SafeConfig;
  compiler: ContextCompiler;
  say: Say;
  ref?: string;
  /** What was already read of this commit. */
  code?: CodeLook;
  /** Who may use what in the version before: removing a guard does not make a page public. */
  access?: AccessRow[];
}): Promise<SecurityReport> {
  const commit = commitOf(o.repoPath, o.ref);
  if (!o.code) o.say("Looking for keys in the code and its Git history, and for old libraries");
  const reading = o.code ? Promise.resolve(o.code) : lookAtCode({ repoPath: o.repoPath, commit, askPublicList: o.cfg.libraries, history: true });
  reading.catch(() => {}); // when the app fails first, that is the error to report
  return withApp({ ...o, commit }, async (world) => {
    if (o.access) keepLevels(world.rows, o.access);
    const settings = await settingsFindings(world);
    const attacks = await attackAll(world, o.say);
    // Last, so that everything the app stored from the requests is looked at too.
    const data = await dataFindings(world);
    const code = await reading;
    const findings = [...attacks, ...settings, ...data.findings, ...code.findings];
    const unknown = o.cfg.webhooks.filter((w) => !world.rows.some((r) => r.page.id === w.request)).map((w) => w.request);
    const now = new Date();
    return {
      schemaVersion: "1" as const,
      kind: "check" as const,
      runId: newRunId("check", now),
      createdAt: now.toISOString(),
      commit,
      access: world.rows.map(toAccessRow),
      findings,
      notCovered: NOT_COVERED,
      notes: [...world.notes, ...code.notes, ...(unknown.length ? [`Not checked, because the app has no such page: ${unknown.join(", ")}, under \`webhooks\` in safebuddy.yml.`] : [])],
    };
  });
}

/** Only the checks that read: keys and libraries. Nothing is started, so no settings and no approval are needed. */
export async function runCodeCheck(o: { repoPath: string; say: Say; askPublicList: boolean; ref?: string }): Promise<SecurityReport> {
  const commit = commitOf(o.repoPath, o.ref);
  o.say("Looking for keys in the code and its Git history, and for old libraries");
  const { findings, notes } = await lookAtCode({ ...o, commit, history: true });
  const now = new Date();
  return {
    schemaVersion: "1",
    kind: "check",
    runId: newRunId("code", now),
    createdAt: now.toISOString(),
    commit,
    access: [],
    findings,
    notCovered: ["everything that needs the running app: who may open what, headers, cookies, other websites, logs, prices, payment messages and stored data", ...NOT_COVERED],
    notes,
  };
}
