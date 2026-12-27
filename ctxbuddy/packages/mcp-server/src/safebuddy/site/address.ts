/**
 * The light check: all that SafeBuddy does with a website it has no code for. A few normal page visits and
 * no attack. More pages need proof of the owner; there is no setting that turns this into an attack.
 */
import { randomBytes } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import type { SecurityFinding } from "@ctx-compile/contract";
import { storeDir } from "../../store.js";
import { projectFinding } from "../checks/check.js";
import { keysIn } from "../code/keys.js";
import { askOsv, keyOf, worst, type Library, type LookUp } from "../code/libraries.js";
import { FOREIGN } from "./app.js";
import { cookieFindings, headerFindings, readCookie, type Shown } from "./rules.js";
import { isThisComputer, visit } from "./visit.js";

const PROOF_PATH = "/.well-known/safebuddy-verify.txt";
const LIMITS = { anybody: { pages: 5, scripts: 8 }, owner: { pages: 30, scripts: 30 } };
const PAUSE_MS = 150;
/** After this, no further page is opened: whoever asked is waiting. */
const TIME_MS = 40_000;

export interface SiteReport {
  address: string;
  owner: boolean;
  visited: number;
  findings: SecurityFinding[];
  notes: string[];
}

/** The code that the owner of a host publishes. The same one is shown until the file is deleted. */
export function ownerCode(host: string): { code: string; where: string } {
  const file = path.join(storeDir(), "safebuddy-hosts.json");
  let codes: Record<string, string> = {};
  try {
    codes = JSON.parse(fs.readFileSync(file, "utf-8")) as Record<string, string>;
  } catch {
    // the first host
  }
  if (typeof codes[host] !== "string") {
    codes[host] = `safebuddy-${randomBytes(16).toString("hex")}`;
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, `${JSON.stringify(codes, null, 2)}\n`, { mode: 0o600 });
  }
  return { code: codes[host], where: `https://${host}${PROOF_PATH}` };
}

export function readAddress(raw: string): URL {
  let url: URL;
  try {
    url = new URL(/^[a-z][a-z\d+.-]*:\/\//i.test(raw) ? raw : `${/^(?:localhost|127\.)/i.test(raw) ? "http" : "https"}://${raw}`);
  } catch {
    throw new Error(`"${raw}" is not a website address.`);
  }
  if (!/^https?:$/.test(url.protocol) || url.username || url.password) throw new Error("Give a normal website address, like https://example.com, without a name or password in it.");
  url.hash = "";
  return url;
}

const site = (url: URL) => url.hostname.replace(/^www\./, "");

/** Opens an address and follows redirects within the same website. */
async function open(address: string): Promise<{ last: Shown; leaves?: string }> {
  let last = await visit(address);
  for (let i = 0; i < 5 && last.status >= 300 && last.status < 400 && last.headers.location; i++) {
    const next = new URL(last.headers.location, last.address);
    if (site(next) !== site(new URL(address))) return { last, leaves: next.origin };
    last = await visit(next.href);
  }
  return { last };
}

function linked(page: Shown, pattern: RegExp): string[] {
  const out: string[] = [];
  for (const [, link] of page.text.matchAll(pattern)) {
    try {
      const url = new URL(link.replaceAll("&amp;", "&"), page.address);
      url.hash = "";
      out.push(url.href);
    } catch {
      // not an address
    }
  }
  return out;
}
/** Opening these can change something or end a session, so a check that only looks leaves them alone. */
const LEAVE_ALONE = /log-?(?:out|off)|sign-?out|delete|remove|unsubscribe|cancel|confirm|add-to|\.(?:pdf|zip|png|jpe?g|gif|svg|webp|mp4|css|ico|xml|exe|dmg)(?:$|\?)/i;

/** Library versions that a website shows: in the addresses of its scripts, and in their first lines. */
export function visibleLibraries(scripts: string[], opened: Shown[]): Library[] {
  const out = new Map<string, Library>();
  const add = (name: string, version: string) => {
    const l: Library = { ecosystem: "npm", name: name.toLowerCase().replace(/\.js$/, ""), version, dev: false, neededBy: [] };
    out.set(keyOf(l), l);
  };
  for (const address of scripts) {
    const at = decodeURIComponent(address);
    const m = /\/(@[\w.-]+\/[\w.-]+|[\w.-]+)@(\d+\.\d+\.\d+)/.exec(at) ?? /\/libs\/([\w.-]+)\/(\d+\.\d+\.\d+)\//.exec(at) ?? /\/([a-z][a-z.-]*?)[-.](\d+\.\d+\.\d+)(?:\.slim)?(?:\.min)?\.js/i.exec(at);
    if (m) add(m[1], m[2]);
  }
  for (const s of opened) {
    const m = /^\s*\/\*!?[\s*]*(?:@license\s+)?(jQuery|Bootstrap|Vue\.js|AngularJS|Lodash|Handlebars|Moment\.js|DOMPurify|React)(?: JavaScript Library)?\s+v?(\d+\.\d+\.\d+)/i.exec(s.text.slice(0, 400));
    if (m) add({ "vue.js": "vue", angularjs: "angular", "moment.js": "moment" }[m[1].toLowerCase()] ?? m[1], m[2]);
  }
  return [...out.values()];
}

export async function checkAddress(raw: string, o: { say?: (line: string) => void; lookUp?: LookUp } = {}): Promise<SiteReport> {
  const url = readAddress(raw);
  const here = isThisComputer(url.hostname);
  const say = o.say ?? (() => {});
  const findings: SecurityFinding[] = [];
  const notes: string[] = [];
  let visited = 0;
  const until = Date.now() + TIME_MS;
  const add = (check: string, asvs: string, place: string, f: Pick<SecurityFinding, "result" | "reason" | "severity">) => findings.push(projectFinding({ check, asvs, place, cause: `${check}:${url.host}`, ...f }));
  const look = async (address: string) => {
    if (visited++ > 0 && !here) await new Promise((r) => setTimeout(r, PAUSE_MS));
    return open(address);
  };

  let start: Shown;
  try {
    const { last, leaves } = await look(url.href);
    if (leaves) throw new Error(`The address leads to another website, ${leaves}. Check that one if it is yours.`);
    start = last;
  } catch (e) {
    const code = (e as NodeJS.ErrnoException).code ?? "";
    if (!/CERT|SELF_SIGNED|UNABLE_TO|ERR_TLS|ERR_SSL/.test(code)) throw e;
    add("encryption", "12.2.2", "certificate", { result: "HOLE PROVEN", severity: "high", reason: `browsers do not accept the site's certificate (${code}): visitors see a warning, and somebody in between could read along` });
    return { address: url.href, owner: false, visited, findings, notes: ["Nothing else was looked at, because the connection is not safe."] };
  }
  const base = new URL(start.address);
  const encrypted = base.protocol === "https:";

  // Is the visitor of the old, unencrypted address sent on?
  if (here) add("encryption", "12.2.1", "encryption", { result: "DOESN'T APPLY", reason: "the site runs on this computer" });
  else if (!encrypted) add("encryption", "12.2.1", "encryption", { result: "HOLE PROVEN", severity: "high", reason: "the site is shown without encryption: everybody on the way can read and change it" });
  else if (base.port) add("encryption", "12.2.1", "encryption", { result: "SAFE", reason: "the site is encrypted and its certificate is accepted" });
  else {
    const plain = await look(`http://${base.host}/`).catch(() => null);
    const open = plain && plain.last.status < 300 && new URL(plain.last.address).protocol === "http:";
    add("encryption", "12.2.1", "encryption", open ? { result: "HOLE PROVEN", severity: "medium", reason: "http:// shows the site too, without sending visitors on to https://" } : { result: "SAFE", reason: "the certificate is accepted, and http:// does not show the site" });
  }

  let owner = here;
  if (!here && encrypted) {
    const { code } = ownerCode(base.host);
    const shown = await visit(`${base.origin}${PROOF_PATH}`).catch(() => null);
    owner = shown?.status === 200 && shown.text.trim() === code;
    visited++;
  }
  const limit = owner ? LIMITS.owner : LIMITS.anybody;
  say(`${base.host}: at most ${limit.pages} pages and ${limit.scripts} scripts, no attack`);

  const pages = [start];
  const scripts = new Set<string>();
  const waiting = [start.address];
  const known = new Set(waiting);
  const collect = (page: Shown) => {
    for (const s of linked(page, /<script\b[^>]*\bsrc=["']?([^"'\s>]+)/gi)) scripts.add(s);
    for (const l of linked(page, /<a\b[^>]*\bhref=["']([^"'#][^"']*)["']/gi)) {
      if (known.has(l) || new URL(l).origin !== base.origin || LEAVE_ALONE.test(l)) continue;
      known.add(l);
      waiting.push(l);
    }
  };
  collect(start);
  for (let i = 1; i < waiting.length && pages.length < limit.pages && Date.now() < until; i++) {
    const page = await look(waiting[i]).catch(() => null);
    if (!page || page.leaves || new URL(page.last.address).origin !== base.origin) continue;
    pages.push(page.last);
    if (/html/i.test(page.last.type)) collect(page.last);
  }
  const opened: Shown[] = [];
  for (const s of [...scripts].filter((x) => new URL(x).origin === base.origin).slice(0, limit.scripts)) {
    if (Date.now() > until) break;
    const script = await look(s).catch(() => null);
    if (script?.last.status === 200) opened.push(script.last);
  }

  findings.push(...headerFindings([...pages, ...opened], url.host, encrypted));
  const cookies = pages.flatMap((p) => p.headers["set-cookie"] ?? []).map(readCookie).filter((c) => /sess|sid|auth|token|jwt/i.test(c.name) && !/csrf|xsrf/i.test(c.name));
  findings.push(...cookieFindings([...new Map(cookies.map((c) => [c.name, c])).values()], url.host, encrypted));

  visited++;
  const asked = await visit(start.address, { Origin: FOREIGN }).catch(() => null);
  const readable = asked?.headers["access-control-allow-origin"] === FOREIGN && asked.headers["access-control-allow-credentials"] === "true";
  add("cross-site-reading", "3.4.2", "other websites", readable
    ? { result: "POSSIBLE", severity: "high", reason: "the site lets every website read its answers in the name of a visitor. If pages behind the login answer like this too, private data is open" }
    : { result: "SAFE", reason: "a made-up website may not read answers in the name of a visitor. Only the first page was asked, without a login" });

  const keys = [...pages, ...opened].flatMap((s) => keysIn(new URL(s.address).pathname, s.text, true));
  for (const k of new Map(keys.map((k) => [`${k.kind} ${k.file}`, k])).values()) {
    add("leaked-key", "13.3.1", `${k.file}: ${k.kind}`, { result: k.sure ? "HOLE PROVEN" : "POSSIBLE", severity: k.sure ? "high" : "low", reason: k.sure ? `${k.kind} is in a file that everybody can open, line ${k.line}. Replace it where it was made, then keep it on the server` : `${k.kind} is in a public file, line ${k.line}; some are public on purpose, if they are limited to this website` });
  }
  if (keys.length === 0) add("leaked-key", "13.3.1", "keys in public files", { result: "SAFE", reason: `none in ${pages.length} pages and ${opened.length} scripts` });

  const libraries = visibleLibraries([...scripts], opened);
  if (libraries.length === 0) add("old-library", "15.2.1", "visible libraries", { result: "NOT CHECKED", reason: "the site shows no library versions; with the code, SafeBuddy reads them from the lock file" });
  else {
    try {
      const problems = await (o.lookUp ?? askOsv)(libraries);
      for (const l of libraries) {
        const mine = problems.get(keyOf(l));
        add("old-library", "15.2.1", `library ${l.name}`, mine ? { result: "HOLE PROVEN", severity: worst(mine.map((p) => p.severity)), reason: `version ${l.version} has ${mine.length} known problem${mine.length > 1 ? "s" : ""}, for example ${mine[0].id}: ${mine[0].summary}` } : { result: "SAFE", reason: `version ${l.version} has no known problem` });
      }
      notes.push(`Names and versions of ${libraries.length} libraries were compared with osv.dev; the website's address was not sent there.`);
    } catch (e) {
      add("old-library", "15.2.1", "visible libraries", { result: "NOT CHECKED", reason: `the public list could not be asked: ${(e as Error).message}` });
    }
  }
  if (Date.now() > until) notes.push(`The site answers slowly, so not all pages were opened: the check stops after ${TIME_MS / 1000} seconds.`);
  return { address: start.address, owner, visited, findings, notes };
}

const LINE: Record<string, string> = {
  "Content-Security-Policy": "Content-Security-Policy: default-src 'self'; frame-ancestors 'none'   (then add what your pages really load)",
  "Protection against framing": "Content-Security-Policy: frame-ancestors 'none'",
  "X-Content-Type-Options": "X-Content-Type-Options: nosniff",
  "Strict-Transport-Security": "Strict-Transport-Security: max-age=31536000; includeSubDomains",
};

export function siteText(r: SiteReport): string {
  const { findings } = r;
  const host = new URL(r.address).host;
  const part = (title: string, result: SecurityFinding["result"]) => {
    const mine = findings.filter((f) => f.result === result);
    return mine.length === 0 ? [] : ["", title, ...mine.map((f) => `- ${f.severity ? `[${f.severity}] ` : ""}${f.page}: ${f.reason}${result === "HOLE PROVEN" && LINE[f.page] ? `\n    Send: ${LINE[f.page]}` : ""}`)];
  };
  return [
    `SafeBuddy light check of ${r.address}: ${r.visited} normal visits, no attack.`,
    ...part("Wrong:", "HOLE PROVEN"),
    ...part("Possible, for a person to judge:", "POSSIBLE"),
    ...part("Fine:", "SAFE"),
    ...part("Not checked:", "NOT CHECKED"),
    "",
    "This says nothing about logins, private data, payments or what the server does with input. For those, SafeBuddy needs the code and attacks a copy on this computer.",
    ...(r.owner ? [] : [`More pages: if ${host} is yours, publish the code ${ownerCode(host).code} at ${ownerCode(host).where} and check again. Attacks never run on a website.`]),
    ...r.notes,
  ].join("\n");
}
