import type { AccessRow } from "@ctx-compile/contract";
import { matchesPage, type Level, type SafeConfig } from "./config.js";
import { paramsOf, type Page } from "./surface.js";

/** A page and who may use it. `sure` is false when neither the code nor the person says so. */
export interface Row {
  page: Page;
  level: Level;
  sure: boolean;
  why: string;
}

const ADMIN = /admin|staff|superuser|permission_?required/i;
const LOGIN = /auth|login|logged|signed|session|jwt|token|passport|current_?user|protect|require_?user|verify/i;
/** The page's own code turns people away when they are not logged in. */
const TURNS_AWAY = /\b(?:401|403)\b|unauthori[sz]ed|forbidden|\/login\b/i;
const CALLER = /\b(?:req|request|ctx|c|g)\.(?:user|session|auth)\b|\bcurrent_user\b/;

export function rowFor(cfg: SafeConfig, page: Page): Row {
  const row = (level: Level, sure: boolean, why: string): Row => ({ page, level, sure, why });
  const said = cfg.access.find((a) => matchesPage(a.page, page.method, page.path));
  if (said) return row(said.level, true, `${said.page} in safebuddy.yml`);
  if (cfg.webhooks.some((w) => matchesPage(w.request, page.method, page.path))) return row("anyone", true, "webhooks in safebuddy.yml: another company's computer calls it");
  if (cfg.login && matchesPage(cfg.login.request, page.method, page.path)) return row("anyone", true, "the login page");

  const own: Level = paramsOf(page.path).length > 0 ? "owner" : "user";
  const admin = page.guards.find((g) => ADMIN.test(g));
  if (admin) return row("admin", true, `the code puts ${admin} in front of it`);
  if (page.path.split("/").some((s) => /^(?:admin|staff)$/i.test(s))) return row("admin", true, "its address is under /admin");
  const login = page.guards.find((g) => LOGIN.test(g) && !/optional/i.test(g));
  if (login) return row(own, true, `the code puts ${login} in front of it`);
  if (CALLER.test(page.code)) {
    const strict = TURNS_AWAY.test(page.code);
    return row(own, strict, strict ? "its code turns away people who are not logged in" : "its code reads the logged-in user but turns nobody away");
  }
  return row(own, false, "nothing in the code says who may use it");
}

/** `/shop/dashboard/orders/` for `/shop/dashboard/orders/:id`. */
const folders = (path: string): string[] => {
  const parts = path.replace(/\/$/, "").split("/").slice(0, -1);
  return parts.map((_, i) => `${parts.slice(0, parts.length - i).join("/")}/`).filter((f) => f !== "/");
};

/**
 * The access table. A page that only asks for a login, among pages for admins, is suspicious: the
 * person is asked, because its own code cannot tell a mistake from an intention.
 */
export function accessTable(cfg: SafeConfig, pages: Page[]): Row[] {
  const rows = pages.map((p) => rowFor(cfg, p));
  return rows.map((row) => {
    if (row.level === "admin" || row.why.endsWith("in safebuddy.yml")) return row;
    for (const folder of folders(row.page.path)) {
      const beside = rows.filter((r) => r !== row && r.page.path.startsWith(folder));
      if (beside.length < 4) continue;
      const admin = beside.filter((r) => r.level === "admin").length;
      return admin / beside.length >= 0.8 ? { ...row, level: "admin" as const, sure: false, why: `${admin} of ${beside.length} pages beside it are for admins only` } : row;
    }
    return row;
  });
}

/** The same page or hole in two versions, also when a parameter got another name. */
export const withoutNames = (page: string): string => page.replace(/:[A-Za-z_]\w*/g, ":");

/** Pages that were there before keep who may use them. Where that was not clear, the new code may say it. */
export function keepLevels(rows: Row[], before: AccessRow[]): void {
  for (const r of rows) {
    const old = before.find((b) => withoutNames(b.page) === withoutNames(r.page.id));
    if (old && (old.sure || !r.sure)) Object.assign(r, { level: old.level, sure: old.sure, why: old.why });
  }
}

export const toAccessRow = (r: Row): AccessRow => ({ page: r.page.id, level: r.level, sure: r.sure, why: r.why, guards: r.page.guards });
