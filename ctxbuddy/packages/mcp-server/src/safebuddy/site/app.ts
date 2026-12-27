/** Settings of the running copy: headers, cookies, what other websites may read, files that are given out, and the log. */
import fs from "node:fs";
import path from "node:path";
import type { SecurityFinding } from "@ctx-compile/contract";
import { hidePrivate, worked } from "../answers.js";
import { projectFinding, proofOf } from "../checks/check.js";
import { logIn } from "../client.js";
import { filesIn, hideKeys, readText } from "../code/keys.js";
import { atOnce } from "../pool.js";
import type { World } from "../world.js";
import { blockedByOwnPolicy, cookieFindings, headerFindings, readCookie, THE_COPY, type Shown } from "./rules.js";

export const SETTINGS_CHECKS = ["security-headers", "cookie-settings", "cross-site-reading", "exposed-files", "secrets-in-logs"];
export const isSettingsCause = (cause: string): boolean => SETTINGS_CHECKS.includes(cause.split(":")[0]);

/** Names under `.example` belong to nobody. */
export const FOREIGN = "https://safebuddy-check.example";
const MAX_PAGES = 25;
const MAX_PARTS = 40;
const LONG = 12;

type Part = Pick<SecurityFinding, "result" | "reason" | "severity" | "proof">;

/** One finding of a check that looks at the app as a whole. */
const whole = (check: string, asvs: string, place: string, f: Part) => projectFinding({ check, asvs, place, cause: `${check}:app`, ...f });

function shownBy(world: World): Shown[] {
  return [...world.allSeen()].map(({ path: address, answer }) => ({ address, ...answer }));
}

/**
 * What a visitor's browser would miss: parts of a page that the app's own policy blocks, or that are not given out.
 * The keys are for comparing two versions. They do not name the page that showed the part first, because
 * pages are opened at the same time and that can be another one each time.
 */
export async function brokenPages(world: World): Promise<Map<string, string>> {
  const base = `http://127.0.0.1:${world.app.port}`;
  const out = new Map<string, string>();
  const kindOf = (address: string): string =>
    world.rows.find((r) => r.page.method === "GET" && new RegExp(`^${r.page.path.replace(/[.*+?^${}()|[\]\\]/g, "\\$&").replace(/:\w+/g, "[^/]+")}$`).test(address.split("?")[0]))?.page.path ?? address;
  const parts = new Map<string, string>();
  for (const s of shownBy(world)) {
    if (s.status !== 200 || !/html/i.test(s.type)) continue;
    for (const what of blockedByOwnPolicy(s, base)) out.set(`${kindOf(s.address)} blocks ${what}`, `${s.address}: the page's own Content-Security-Policy blocks ${what}`);
    for (const [, src, href] of s.text.matchAll(/<(?:script|img)\b[^>]*\bsrc=["']?([^"'\s>]+)|<link\b[^>]*\bhref=["']?([^"'\s>]+)/gi)) {
      const page = new URL(s.address, base).href;
      const url = URL.canParse(src ?? href, page) ? new URL(src ?? href, page) : null;
      if (url?.origin === base && !parts.has(url.pathname)) parts.set(url.pathname, s.address);
    }
  }
  // In a fixed order, so that both versions are asked for the same ones when there are too many.
  await atOnce([...parts].sort(([a], [b]) => (a < b ? -1 : 1)).slice(0, MAX_PARTS), async ([part, page]) => {
    if ((await world.get("nobody").send("GET", decodeURI(part))).status >= 400) out.set(`needs ${part}`, `${page} needs ${part}, which is not given out`);
  });
  return out;
}

/** May another website read what this one shows a logged-in visitor? */
async function crossSite(world: World): Promise<SecurityFinding> {
  const say = (f: Part) => whole("cross-site-reading", "3.4.2", "private answers", f);
  const who = (["a", "b", "admin"] as const).find((w) => world.has(w));
  if (!who) return say({ result: "NOT CHECKED", reason: "nobody can log in, so there is no private answer" });
  const visitor = world.get(who);
  if (visitor.token !== undefined) return say({ result: "DOESN'T APPLY", reason: "the login is a token, which a browser does not send along for other websites" });
  const pages = world.rows
    .filter((r) => r.page.method === "GET" && r.level !== "anyone")
    .map((r) => r.page.path)
    .filter((p) => {
      const seen = world.seen(who, p);
      return seen !== undefined && worked(seen);
    })
    .slice(0, MAX_PAGES);
  if (pages.length === 0) return say({ result: "NOT CHECKED", reason: "no page was found that needs a login and opens without a parameter" });

  const readable = async (page: string, origin: string) => {
    const answer = await visitor.send("GET", page, { headers: { Origin: origin } });
    const allowed = answer.headers["access-control-allow-origin"] === origin && answer.headers["access-control-allow-credentials"] === "true";
    return allowed && worked(answer) ? { page, origin, answer } : null;
  };
  // Websites that the code allows. A check that only compares the beginning or the end lets lookalikes in too.
  const named = new Set<string>();
  for (const f of (await filesIn(world.app.dir)).filter((x) => /\.(?:[cm]?[jt]sx?|py|json|ya?ml|toml|env)$/.test(x))) {
    for (const [origin] of (readText(world.app.dir, f) ?? "").matchAll(/https?:\/\/[\w-]+(?:\.[\w-]+)+(?=["'`,\s/:]|$)/g)) named.add(origin);
  }
  const trusted = (await atOnce([...named].slice(0, 60), (origin) => readable(pages[0], origin))).flatMap((r) => r ?? []).map((r) => new URL(r.origin).hostname);
  const lookalikes = trusted.flatMap((host) => [`https://${host}.safebuddy-check.example`, `https://safebuddy-check${host}`]);
  const tries = [...pages.flatMap((p) => [FOREIGN, "null"].map((o) => [p, o])), ...lookalikes.map((o) => [pages[0], o])];
  const open = (await atOnce(tries, ([p, o]) => readable(p, o))).flatMap((r) => r ?? []);
  if (open.length === 0) return say({ result: "SAFE", reason: `${pages.length} private pages were asked for in the name of another website, and none may be read there${trusted.length ? `. Allowed on purpose: ${trusted.join(", ")}` : ""}` });
  const [first] = open;
  const strict = (visitor.welcome?.headers["set-cookie"] ?? []).map(readCookie).some((c) => /^(?:lax|strict)$/.test(c.sameSite ?? ""));
  const found = [...new Set(open.map((o) => o.page))];
  return say({
    result: "HOLE PROVEN",
    severity: strict ? "medium" : "high",
    reason: `a page on ${first.origin === "null" ? "any website (sent as \"null\")" : first.origin} may read what a logged-in visitor sees on ${found.slice(0, 3).join(", ")}${found.length > 3 ? ` and ${found.length - 3} more` : ""}${strict ? ". Only the cookie's SameSite setting still stops most browsers" : ""}`,
    proof: {
      ...proofOf(who, `GET ${first.page} with Origin: ${first.origin}`, first.answer),
      answer: `Access-Control-Allow-Origin: ${first.origin}, Access-Control-Allow-Credentials: true`,
    },
  });
}

const GIVEN_OUT = /^(?:robots\.txt|index\.html?|manifest\.json|favicon.*|sw\.js|.*\.(?:html?|css|svg|png|jpe?g|ico|webp|md))$/i;

/** Does the web server hand out the project's own files? */
async function exposedFiles(world: World): Promise<SecurityFinding> {
  const { dir } = world.app;
  const { database } = world.cfg;
  const own = (await filesIn(dir)).filter((f) => !f.includes("/") && !GIVEN_OUT.test(f)).slice(0, MAX_PAGES);
  const files = [...own, ...(database.kind === "file" ? [database.file.replace(/\\/g, "/")] : []), ".git"];
  const nobody = world.get("nobody");
  const open = (
    await atOnce(files, async (f) => {
      const full = path.join(dir, f);
      if (!fs.statSync(full, { throwIfNoEntry: false })?.isFile()) return null;
      const answer = await nobody.send("GET", `/${f}`);
      // The first part is enough, and does not change when the app writes to its database.
      const start = fs.readFileSync(full).subarray(0, 2000).toString("utf-8").trim().slice(0, 500);
      return answer.status === 200 && start.length > 10 && answer.text.trim().startsWith(start) ? f : null;
    })
  ).flatMap((f) => f ?? []);
  const say = (f: Part) => whole("exposed-files", "13.4.1", "the project's own files", f);
  if (open.length === 0) return say({ result: "SAFE", reason: `${files.length} files of the project were asked for, and none was given out` });
  return say({ result: "HOLE PROVEN", severity: "high", reason: `everybody can download ${open.slice(0, 5).join(", ")}${open.length > 5 ? ` and ${open.length - 5} more` : ""} from the app` });
}

/** Files the app writes its log to, in its copy. */
function logFiles(dir: string): Map<string, number> {
  const out = new Map<string, number>();
  for (const f of fs.readdirSync(dir, { recursive: true, encoding: "utf-8" })) {
    if (/\.log$/i.test(f) && !/node_modules|[\\/]\.git[\\/]/.test(f)) out.set(f, fs.statSync(path.join(dir, f), { throwIfNoEntry: false })?.size ?? 0);
  }
  return out;
}

/** Logs in, once rightly and once wrongly, and looks for the password and the session in what the app wrote down. */
async function logs(world: World): Promise<SecurityFinding> {
  const say = (f: Part) => whole("secrets-in-logs", "16.2.5", "the app's output", f);
  const { login, users } = world.cfg;
  if (!login || !users.a) return say({ result: "NOT CHECKED", reason: "nobody can log in" });
  const secretField = (k: string) => /pass|pwd|secret|pin|token/i.test(k);
  const field = Object.keys(users.a).find(secretField);
  const { dir, port } = world.app;
  const before = logFiles(dir);
  const heard = world.app.listen();
  const secrets: Array<[string, string]> = [];
  const add = (what: string, value: string | undefined) => value && value.length >= LONG && secrets.push([what, value]);

  const visitor = await logIn("a", port, login, users.a);
  if (field) add("a password", users.a[field]);
  add("the token of a login", visitor.token);
  for (const [name, value] of visitor.cookies) if (!/csrf|xsrf/i.test(name)) add("the cookie of a login", value);
  const page = world.rows.find((r) => r.page.method === "GET" && r.level !== "anyone" && world.seen("a", r.page.path));
  if (page) await visitor.send("GET", page.page.path);
  if (field) {
    const wrong = `${world.marker()}-wrong`;
    await logIn("a", port, login, { ...users.a, [field]: wrong }).catch(() => {});
    add("a password that was typed wrong", wrong);
  }
  await new Promise((r) => setTimeout(r, 400));

  const texts: Array<[string, string]> = [["the app's output", heard()]];
  for (const [f, size] of logFiles(dir)) {
    const start = before.get(f) ?? 0;
    if (size > start) texts.push([f.replace(/\\/g, "/"), fs.readFileSync(path.join(dir, f)).subarray(start, start + 2_000_000).toString("utf-8")]);
  }
  if (secrets.length === 0) return say({ result: "NOT CHECKED", reason: `the test user's password has fewer than ${LONG} characters, so finding it in a log would prove nothing` });
  for (const [where, all] of texts) {
    for (const [what, value] of secrets) {
      const line = all.split(/\r?\n/).find((l) => l.includes(value) || l.includes(encodeURIComponent(value)));
      if (line === undefined) continue;
      const shown = secrets.reduce((l, [, v]) => l.replaceAll(v, "<hidden>").replaceAll(encodeURIComponent(v), "<hidden>"), line);
      return say({ result: "HOLE PROVEN", severity: "medium", reason: `${what} is written to ${where}: ${hideKeys(hidePrivate(shown, 160))}` });
    }
  }
  return say({ result: "SAFE", reason: `after a right and a wrong login, neither password nor session is in ${texts.map(([w]) => w).join(", ")}` });
}

/** All settings of the running copy. Changes nothing but the logins. `only` is a cause. */
export async function settingsFindings(world: World, only?: string): Promise<SecurityFinding[]> {
  const wanted = (check: string) => only === undefined || only.startsWith(`${check}:`);
  const cookies = (["a", "admin"] as const).flatMap((w) => (world.has(w) ? (world.get(w).welcome?.headers["set-cookie"] ?? []) : [])).map(readCookie);
  const session = [...new Map(cookies.filter((c) => c.value && !/csrf|xsrf|lang|theme|message/i.test(c.name)).map((c) => [c.name, c])).values()];
  const failed = (check: string, place: string) => (e: Error) => whole(check, "", place, { result: "NOT CHECKED", reason: e.message });
  return [
    ...(wanted("security-headers") ? headerFindings(shownBy(world), THE_COPY, false) : []),
    ...(wanted("cookie-settings") ? cookieFindings(session, "app", false) : []),
    ...(wanted("cross-site-reading") ? [await crossSite(world).catch(failed("cross-site-reading", "private answers"))] : []),
    ...(wanted("exposed-files") ? [await exposedFiles(world).catch(failed("exposed-files", "the project's own files"))] : []),
    ...(wanted("secrets-in-logs") ? [await logs(world).catch(failed("secrets-in-logs", "the app's output"))] : []),
  ];
}
