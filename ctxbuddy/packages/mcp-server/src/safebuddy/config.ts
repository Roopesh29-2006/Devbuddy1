/**
 * safebuddy.yml: test users, how they log in, and the test database. It is its own file because
 * DevBuddy refuses sections it does not know in devbuddy.yml.
 */
import { createHash } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { parse } from "yaml";
import { readAppConfig, type AppConfig } from "../appConfig.js";
import { normalizePage, pageMatches } from "../devbuddy.js";

export const CONFIG_NAME = "safebuddy.yml";

/** Who may use a page. `owner`: a logged-in user, for their own items only. */
export const LEVELS = ["anyone", "user", "owner", "admin"] as const;
export type Level = (typeof LEVELS)[number];
export type UserName = "a" | "b" | "admin";

export interface LoginConfig {
  /** `POST /api/login` */
  request: string;
  /** `{name}` is replaced by that field of the user. */
  body: Record<string, string>;
  send: "json" | "form";
  /** A page with the login form, opened first for its hidden fields. */
  page?: string;
  /** Field of the JSON answer that holds a token, sent as `Authorization: Bearer`. */
  token?: string;
}

/** How a provider signs its messages: one of the common ways, or a header with an HMAC-SHA256 of the message. */
export type SignConfig = "stripe" | "github" | "shopify" | "razorpay" | "standard" | { header: string; before?: string; encoding?: "hex" | "base64" };
const SIGNS = ["stripe", "github", "shopify", "razorpay", "standard"];

/** A page that another company's computer calls, such as a payment provider. */
export interface WebhookConfig {
  /** `POST /api/webhooks/payment` */
  request: string;
  /** The test secret itself. In the file stands the name of a variable under `env`, so that the app gets the same one. */
  secret: string;
  sign: SignConfig;
  /** An example message. `{marker}`: a number of its own for each message; `{item}`: the newest item on `shows`. */
  body: unknown;
  /** A page where user A sees what a message did. */
  shows: string;
}

export type TestDatabase =
  | { kind: "file"; file: string }
  | { kind: "memory" }
  | { kind: "url"; variable: string; url: string };

export interface SafeConfig {
  file: string;
  app: AppConfig;
  database: TestDatabase;
  /** Fills the test database; runs in the copy before every start. */
  setup?: string;
  env: Record<string, string>;
  users: Partial<Record<UserName, Record<string, string>>>;
  login?: LoginConfig;
  /** Requests that give each test user something of their own; `{marker}` is a different word for each. */
  make: Array<{ request: string; body: unknown }>;
  webhooks: WebhookConfig[];
  access: Array<{ page: string; level: Level }>;
  bodies: Record<string, unknown>;
  only: string[];
  skip: string[];
  /** False: names and versions of libraries are not sent to the public list. */
  libraries: boolean;
  /** A person allowed the attacks on GitHub's own computers, for pull requests. */
  onGitHub: boolean;
}

type Section = Record<string, unknown>;
const isSection = (v: unknown): v is Section => typeof v === "object" && v !== null && !Array.isArray(v);
const KNOWN = ["app", "database", "setup", "env", "users", "login", "make", "access", "bodies", "pages", "libraries", "webhooks", "onGitHub"];

/** Keys that work on real money or real accounts. A run with one of these stops. */
const LIVE_KEY = /\b(?:[sr]k_live_|rzp_live_|whsec_live|AKIA[0-9A-Z]{16}\b|ghp_\w{30}|xox[bp]-\d)/;

const LOCAL_HOSTS = new Set(["localhost", "127.0.0.1", "[::1]"]);

export function isLocalUrl(url: string): boolean {
  try {
    return LOCAL_HOSTS.has(new URL(url).hostname);
  } catch {
    return false;
  }
}

function fill(value: unknown, where: string): string {
  return String(value).replace(/\$\{env:(\w+)\}/g, (_, name: string) => {
    const found = process.env[name];
    if (found === undefined) throw new Error(`${where} needs the environment variable ${name}, which is not set.`);
    return found;
  });
}

function readDatabase(raw: unknown): TestDatabase {
  const db = isSection(raw) ? raw : {};
  if (db.inMemory === true) return { kind: "memory" };
  if (typeof db.file === "string") {
    const file = path.normalize(db.file);
    // The same file is read on Windows and Linux, so both ways to leave the project are refused on both.
    if (/^(?:[a-z]:|[\\/])/i.test(db.file) || db.file.split(/[\\/]/).includes("..")) {
      throw new Error("database.file must be inside the project: SafeBuddy uses a new file in its own copy, never your database.");
    }
    return { kind: "file", file };
  }
  if (typeof db.url === "string" && typeof db.variable === "string") {
    const url = fill(db.url, "database.url");
    if (!isLocalUrl(url)) throw new Error("database.url must be a test database on this computer (localhost).");
    if (!/test|safebuddy/i.test(new URL(url).pathname)) {
      throw new Error('database.url: the database name must contain "test" or "safebuddy", so a real one is never used by mistake.');
    }
    return { kind: "url", variable: db.variable, url };
  }
  throw new Error(
    "safebuddy.yml needs a test database, because attacks change data. Use one of:\n" +
      "  database: { file: shop.db }        a SQLite file, made new in SafeBuddy's copy by `setup`\n" +
      "  database: { inMemory: true }       the app keeps its data in memory\n" +
      "  database: { variable: DATABASE_URL, url: postgres://localhost/shop_test }"
  );
}

function strings(raw: unknown, where: string): Record<string, string> {
  if (!isSection(raw)) return {};
  return Object.fromEntries(Object.entries(raw).map(([k, v]) => [k, fill(v, `${where}.${k}`)]));
}

function readWebhooks(raw: unknown, env: Record<string, string>): WebhookConfig[] {
  return (Array.isArray(raw) ? raw : []).filter(isSection).map((w) => {
    const request = normalizePage(String(w.request ?? ""));
    const secret = env[String(w.secret)];
    if (!secret) throw new Error(`webhooks: \`secret\` of ${request} must be the name of a variable under \`env\`, which holds a made-up test secret.`);
    const s = w.sign;
    const own = isSection(s) && typeof s.header === "string";
    if (!own && !SIGNS.includes(String(s))) throw new Error(`webhooks: \`sign\` of ${request} must be one of ${SIGNS.join(", ")}, or { header: X-My-Signature, before: "sha256=", encoding: hex }.`);
    if (typeof w.shows !== "string") throw new Error(`webhooks: ${request} needs \`shows\`: a page where user A sees what a message did, for example "GET /api/orders".`);
    return {
      request,
      secret,
      sign: own ? { header: String(s.header), ...(s.before === undefined ? {} : { before: String(s.before) }), encoding: s.encoding === "base64" ? "base64" : "hex" } : (s as SignConfig),
      body: w.body ?? {},
      shows: normalizePage(w.shows),
    };
  });
}

const list = (v: unknown): string[] => (Array.isArray(v) ? v.map(String) : typeof v === "string" ? [v] : []);

export function readSafeConfig(repoPath: string, name = CONFIG_NAME): SafeConfig {
  const file = path.resolve(repoPath, name);
  if (!fs.existsSync(file)) {
    throw new Error(`${file} does not exist. SafeBuddy needs test users and a test database; see docs/SAFEBUDDY.md for an example.`);
  }
  let root: Section;
  try {
    const parsed: unknown = parse(fs.readFileSync(file, "utf-8"));
    root = isSection(parsed) ? parsed : {};
  } catch (e) {
    throw new Error(`${file} could not be read: ${(e as Error).message.split("\n")[0]}`);
  }
  const unknown = Object.keys(root).filter((k) => !KNOWN.includes(k));
  if (unknown.length > 0) throw new Error(`${name}: unknown section ${unknown.join(", ")}. Known: ${KNOWN.join(", ")}.`);

  const app = readAppConfig(path.resolve(path.dirname(file), String(root.app ?? "devbuddy.yml")));
  if (!app.local) throw new Error("SafeBuddy only attacks an app it starts itself on this computer; devbuddy.yml points to another host.");
  if (!app.command && !app.jar) throw new Error(`${app.file} needs start.command, so SafeBuddy can start its own copy.`);

  const env = strings(root.env, "env");
  for (const [k, v] of Object.entries(env)) {
    if (LIVE_KEY.test(v)) throw new Error(`env.${k} looks like a live key. SafeBuddy only runs with test keys.`);
  }

  const rawUsers = isSection(root.users) ? root.users : {};
  const users: SafeConfig["users"] = {};
  for (const [who, fields] of Object.entries(rawUsers)) {
    if (who !== "a" && who !== "b" && who !== "admin") throw new Error(`users: unknown user "${who}". Use a, b and admin.`);
    users[who] = strings(fields, `users.${who}`);
  }

  let login: LoginConfig | undefined;
  if (isSection(root.login)) {
    const l = root.login;
    if (typeof l.request !== "string") throw new Error('login.request is needed, for example "POST /api/login".');
    login = {
      request: normalizePage(l.request),
      body: strings(l.body, "login.body"),
      send: l.send === "form" ? "form" : "json",
      ...(typeof l.page === "string" ? { page: l.page } : {}),
      ...(typeof l.token === "string" ? { token: l.token } : {}),
    };
  }

  const access = Object.entries(isSection(root.access) ? root.access : {}).map(([page, level]) => {
    if (!LEVELS.includes(level as Level)) throw new Error(`access: "${page}" must be one of ${LEVELS.join(", ")}.`);
    return { page, level: level as Level };
  });
  const make = (Array.isArray(root.make) ? root.make : []).filter(isSection).map((m) => ({ request: normalizePage(String(m.request)), body: m.body }));
  const pages = isSection(root.pages) ? root.pages : {};

  return {
    file,
    app,
    database: readDatabase(root.database),
    ...(typeof root.setup === "string" ? { setup: root.setup } : {}),
    env,
    users,
    ...(login ? { login } : {}),
    make,
    webhooks: readWebhooks(root.webhooks, env),
    access,
    bodies: Object.fromEntries(Object.entries(isSection(root.bodies) ? root.bodies : {}).map(([p, b]) => [normalizePage(p), b])),
    only: list(pages.only),
    skip: list(pages.skip),
    libraries: root.libraries !== false,
    onGitHub: root.onGitHub === true,
  };
}

/** The one setting that also counts without a test database: may library names be sent to the public list? */
export function mayAskPublicList(repoPath: string, name = CONFIG_NAME): boolean {
  try {
    return (parse(fs.readFileSync(path.resolve(repoPath, name), "utf-8")) as Section | null)?.libraries !== false;
  } catch (e) {
    // A file that cannot be read may say no.
    return (e as NodeJS.ErrnoException).code === "ENOENT";
  }
}

/** `* /admin/*` and `/admin/*` mean every method. */
export function matchesPage(pattern: string, method: string, pagePath: string): boolean {
  const p = pattern.trim();
  const bare = p.startsWith("/") ? p : p.startsWith("* ") ? p.slice(2) : null;
  return bare === null ? pageMatches(p, `${method} ${pagePath}`) : pageMatches(`${method} ${bare}`, `${method} ${pagePath}`);
}

/** What a person approves: the commands SafeBuddy runs and the data it uses. Changing one asks again. */
export function approvalKey(cfg: SafeConfig): string {
  const what = [cfg.app.command, cfg.app.build, cfg.app.jar, cfg.app.port, cfg.setup, cfg.database, cfg.env, cfg.app.testCommand];
  return createHash("sha256").update(JSON.stringify(what)).digest("hex").slice(0, 16);
}
