/** What a browser is told by an answer's headers and cookies. Pure rules: used on the running copy and on a website address. */
import { createHash } from "node:crypto";
import type { IncomingHttpHeaders } from "node:http";
import type { SecurityFinding, Severity } from "@ctx-compile/contract";
import { projectFinding } from "../checks/check.js";

export interface Shown {
  address: string;
  status: number;
  type: string;
  text: string;
  headers: IncomingHttpHeaders;
}

const head = (s: Shown, name: string): string => String(s.headers[name] ?? "");
const isPage = (s: Shown): boolean => /html/i.test(s.type);

type Policy = Map<string, string[]>;

function readPolicy(value: string): Policy {
  const out: Policy = new Map();
  for (const part of value.split(";")) {
    const [name, ...sources] = part.trim().split(/\s+/);
    if (name && !out.has(name.toLowerCase())) out.set(name.toLowerCase(), sources);
  }
  return out;
}

/** The page's Content-Security-Policy, from the header or from the page itself. */
function policyOf(s: Shown): Policy | null {
  const meta = /<meta[^>]+http-equiv=["']?content-security-policy["']?[^>]*\bcontent="([^"]*)"/i.exec(s.text)?.[1];
  const value = head(s, "content-security-policy") || meta;
  return value ? readPolicy(value) : null;
}

const sourcesFor = (p: Policy, kind: string): string[] | undefined => p.get(`${kind}-elem`) ?? p.get(kind) ?? p.get("default-src");
const hasKey = (sources: string[]): boolean => sources.some((x) => /^'(?:nonce-|sha\d+-|strict-dynamic)/i.test(x));

/** What makes a policy useless against a script that got into the page. */
function weakPolicy(p: Policy): string | null {
  const scripts = sourcesFor(p, "script-src");
  if (!scripts) return "does not say where scripts may come from";
  if (hasKey(scripts)) return null;
  const open = scripts.find((x) => /^(?:'unsafe-inline'|\*|https?:|data:)$/i.test(x));
  return open ? `allows every script with ${open}` : null;
}

interface HeaderRule {
  name: string;
  asvs: string;
  severity: Severity;
  /** Only pages that a browser shows. */
  pages?: true;
  https?: true;
  /** What is wrong with this answer, or null. */
  wrong(s: Shown): string | null;
}

const YEAR = 31_536_000;
const SERVER_VERSION = "Version of the server";
/** Servers that frameworks start for development. The real site runs behind another one. */
const FOR_DEVELOPMENT = /\b(?:WSGIServer|Werkzeug|SimpleHTTP|BaseHTTP)\b/i;

const HEADERS: HeaderRule[] = [
  {
    name: "Content-Security-Policy",
    asvs: "3.4.3",
    severity: "low",
    pages: true,
    wrong: (s) => {
      const p = policyOf(s);
      if (!p) return "is missing: nothing limits a script that gets into the page";
      return weakPolicy(p);
    },
  },
  {
    name: "Protection against framing",
    asvs: "3.4.6",
    severity: "medium",
    pages: true,
    wrong: (s) => {
      const allowed = readPolicy(head(s, "content-security-policy")).get("frame-ancestors");
      if (allowed ? !allowed.includes("*") : /^\s*(?:deny|sameorigin)\s*$/i.test(head(s, "x-frame-options"))) return null;
      return "is missing: another website can show the page inside its own and make people click in it without knowing. Set frame-ancestors in the Content-Security-Policy";
    },
  },
  {
    name: "X-Content-Type-Options",
    asvs: "3.4.4",
    severity: "low",
    wrong: (s) => (/nosniff/i.test(head(s, "x-content-type-options")) ? null : "is not nosniff: a browser may run an uploaded file as a script"),
  },
  {
    name: "Strict-Transport-Security",
    asvs: "3.4.1",
    severity: "medium",
    https: true,
    wrong: (s) => {
      const age = Number(/max-age="?(\d+)/i.exec(head(s, "strict-transport-security"))?.[1] ?? -1);
      if (age >= YEAR) return null;
      return age < 0 ? "is missing: a browser may still open the site without encryption" : `is only valid for ${Math.round(age / 86_400)} days; a year is needed (max-age=${YEAR})`;
    },
  },
  {
    name: SERVER_VERSION,
    asvs: "13.4.6",
    severity: "low",
    wrong: (s) => {
      const told = ["server", "x-powered-by", "x-aspnet-version"].map((h) => [h, head(s, h)]).find(([, v]) => /\d+\.\d+/.test(v));
      return told ? `is told to everybody: "${told[0]}: ${told[1].slice(0, 60)}"` : null;
    },
  },
];

export const HEADER_CHECK = "security-headers";
/** Instead of a website's name: the app that SafeBuddy started itself. */
export const THE_COPY = "app";
const count = (n: number): string => `${n} answer${n === 1 ? "" : "s"}`;
const some = (all: string[]): string => (all.length > 3 ? `${all.slice(0, 3).join(", ")} and ${all.length - 3} more` : all.join(", "));

/** One finding for each setting, over all answers. */
export function headerFindings(shown: Shown[], where: string, https: boolean): SecurityFinding[] {
  const good = shown.filter((s) => s.status >= 200 && s.status < 300);
  return HEADERS.map((rule) => {
    const add = (result: SecurityFinding["result"], reason: string) =>
      projectFinding({ check: HEADER_CHECK, asvs: rule.asvs, place: rule.name, cause: `${HEADER_CHECK}:${where}`, result, reason, ...(result === "HOLE PROVEN" ? { severity: rule.severity } : {}) });
    if (rule.https && !https) return add("NOT CHECKED", "the copy on this computer runs without HTTPS; check the real address with `safebuddy site <address>`");
    if (rule.name === SERVER_VERSION && where === THE_COPY && good.some((s) => FOR_DEVELOPMENT.test(head(s, "server")))) {
      return add("NOT CHECKED", "the copy on this computer runs on a server for development; check the real address with `safebuddy site <address>`");
    }
    const mine = good.filter((s) => !rule.pages || isPage(s));
    if (mine.length === 0) return add("DOESN'T APPLY", rule.pages ? "no web pages were seen, only data" : "no answer was seen");
    const bad = mine.flatMap((s) => {
      const why = rule.wrong(s);
      return why ? [{ s, why }] : [];
    });
    if (bad.length === 0) return add("SAFE", rule.name === SERVER_VERSION ? "is not told" : `as it should be on ${count(mine.length)}`);
    return add("HOLE PROVEN", `${bad[0].why}. Seen on ${bad.length} of ${count(mine.length)}: ${some([...new Set(bad.map((b) => b.s.address))])}`);
  });
}

export interface Cookie {
  name: string;
  value: string;
  httpOnly: boolean;
  secure: boolean;
  sameSite: string | null;
}

export function readCookie(line: string): Cookie {
  const [pair, ...attributes] = line.split(";").map((x) => x.trim());
  const at = pair.indexOf("=");
  const has = (n: string) => attributes.some((a) => a.toLowerCase() === n);
  const site = attributes.find((a) => /^samesite=/i.test(a));
  return { name: pair.slice(0, at), value: pair.slice(at + 1), httpOnly: has("httponly"), secure: has("secure"), sameSite: site ? site.slice(9).toLowerCase() : null };
}

export const COOKIE_CHECK = "cookie-settings";

/** One finding for each cookie that logs somebody in. */
export function cookieFindings(cookies: Cookie[], where: string, https: boolean): SecurityFinding[] {
  const add = (place: string, f: Pick<SecurityFinding, "result" | "reason" | "severity">) => projectFinding({ check: COOKIE_CHECK, asvs: "3.3.4", place, cause: `${COOKIE_CHECK}:${where}`, ...f });
  if (cookies.length === 0) return [add("login cookie", { result: "DOESN'T APPLY", reason: "no cookie that logs somebody in was seen" })];
  return cookies.map((c) => {
    const wrong: Array<[string, Severity]> = [];
    if (!c.httpOnly) wrong.push(["any script in the page can read it (no HttpOnly)", "medium"]);
    if (https && !c.secure) wrong.push(["it is also sent without encryption (no Secure)", "medium"]);
    if (c.sameSite === "none") wrong.push(["it is sent along when another website makes a request (SameSite=None)", "medium"]);
    else if (c.sameSite === null) wrong.push(["it does not say whether other websites' requests may use it (no SameSite)", "low"]);
    const place = `cookie ${c.name}`;
    if (wrong.length > 0) return add(place, { result: "HOLE PROVEN", severity: wrong.some(([, s]) => s === "medium") ? "medium" : "low", reason: wrong.map(([w]) => w).join("; ") });
    return add(place, { result: "SAFE", reason: https ? "HttpOnly, Secure and SameSite are set" : "HttpOnly and SameSite are set. Whether it is Secure shows only on the real address" });
  });
}

function sourceAllows(source: string, url: URL, own: URL): boolean {
  const s = source.toLowerCase();
  if (s === "'self'") return url.origin === own.origin;
  if (s === "*") return /^https?:$/.test(url.protocol);
  if (/^[a-z][a-z\d+.-]*:$/.test(s)) return url.protocol === s;
  const m = /^(?:([a-z][a-z\d+.-]*):\/\/)?(\*\.)?([^/:]+)(?::(\d+|\*))?(\/.*)?$/.exec(s);
  if (!m) return false;
  const [, scheme, any, host, port, path] = m;
  if (scheme && `${scheme}:` !== url.protocol) return false;
  if (any ? !url.hostname.endsWith(`.${host}`) : url.hostname !== host) return false;
  if (port && port !== "*" && port !== (url.port || (url.protocol === "https:" ? "443" : "80"))) return false;
  return !path || (path.endsWith("/") ? url.pathname.startsWith(path) : url.pathname === path);
}

/** Scripts, styles and pictures that the page uses and that its own policy blocks: the usual way a good header breaks a site. */
export function blockedByOwnPolicy(s: Shown, base: string): string[] {
  const policy = isPage(s) ? policyOf(s) : null;
  if (!policy) return [];
  const own = new URL(s.address, base);
  const out = new Set<string>();
  const loads = (kind: string, address: string, what: string) => {
    const sources = sourcesFor(policy, kind);
    if (!sources) return;
    let url: URL;
    try {
      url = new URL(address, own);
    } catch {
      return;
    }
    if (!sources.some((x) => sourceAllows(x, url, own))) out.add(`${what} ${address.slice(0, 80)}`);
  };
  const inline = (kind: string, content: string, attributes: string, what: string) => {
    const sources = sourcesFor(policy, kind);
    if (!sources || (sources.some((x) => /^'unsafe-inline'$/i.test(x)) && !hasKey(sources))) return;
    const nonce = /\bnonce=["']?([^"'\s>]+)/i.exec(attributes)?.[1];
    if (nonce && sources.includes(`'nonce-${nonce}'`)) return;
    if (["sha256", "sha384", "sha512"].some((h) => sources.includes(`'${h}-${createHash(h).update(content).digest("base64")}'`))) return;
    out.add(what);
  };
  for (const [, attributes, content] of s.text.matchAll(/<script\b([^>]*)>([\s\S]*?)<\/script>/gi)) {
    const src = /\bsrc=["']?([^"'\s>]+)/i.exec(attributes)?.[1];
    const nonce = /\bnonce=["']?([^"'\s>]+)/i.exec(attributes)?.[1];
    if (src) {
      if (!nonce || !sourcesFor(policy, "script-src")?.includes(`'nonce-${nonce}'`)) loads("script-src", src, "the script");
    } else if (!/\btype=["']?(?:application\/(?:ld\+)?json|text\/template|importmap)/i.test(attributes) && content.trim()) inline("script-src", content, attributes, "a script written in the page");
  }
  if (/<[a-z][^>]*\son(?:click|submit|change|load|input)=/i.test(s.text)) inline("script-src", "", "", "a button or form with its script in the page (onclick, onsubmit, ...)");
  for (const [, attributes, content] of s.text.matchAll(/<style\b([^>]*)>([\s\S]*?)<\/style>/gi)) inline("style-src", content, attributes, "a style written in the page");
  for (const [tag] of s.text.matchAll(/<link\b[^>]*>/gi)) if (/rel=["']?stylesheet/i.test(tag)) loads("style-src", /\bhref=["']?([^"'\s>]+)/i.exec(tag)?.[1] ?? "", "the style sheet");
  for (const [, src] of s.text.matchAll(/<img\b[^>]*\bsrc=["']?([^"'\s>]+)/gi)) loads("img-src", src, "the picture");
  return [...out];
}
