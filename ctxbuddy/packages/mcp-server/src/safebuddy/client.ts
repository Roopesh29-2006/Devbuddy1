import http from "node:http";
import type { LoginConfig } from "./config.js";
import { hiddenFields } from "./forms.js";

/** The only address SafeBuddy ever sends an attack to. It is not a setting on purpose. */
const HOST = "127.0.0.1";
const TIMEOUT_MS = 20_000;
const MAX_BYTES = 2_000_000;

export interface Answer {
  status: number;
  type: string;
  text: string;
  /** The parsed body of a JSON answer. */
  json?: unknown;
  headers: http.IncomingHttpHeaders;
}

export interface Send {
  body?: unknown;
  as?: "json" | "form";
  headers?: Record<string, string>;
}

/** One visitor: nobody, or a test user with their own cookies and token. */
export class Visitor {
  readonly cookies = new Map<string, string>();
  token?: string;
  /** The answer to the login, for the cookies it sets. */
  welcome?: Answer;

  constructor(
    readonly name: string,
    private readonly port: number
  ) {}

  /** The same visitor with other cookies and token, for broken and edited logins. */
  copy(name: string, change: (value: string) => string): Visitor {
    const v = new Visitor(name, this.port);
    for (const [k, value] of this.cookies) v.cookies.set(k, /csrf|xsrf/i.test(k) ? value : change(value));
    if (this.token !== undefined) v.token = change(this.token);
    return v;
  }

  get loggedIn(): boolean {
    return this.token !== undefined || this.cookies.size > 0;
  }

  /** Pages are opened a few at a time, which can make a small database fail for a moment: such a page is opened again. */
  async send(method: string, pagePath: string, send: Send = {}): Promise<Answer> {
    const answer = await this.sendOnce(method, pagePath, send);
    if (method !== "GET" || answer.status < 500) return answer;
    await new Promise((r) => setTimeout(r, 200));
    return this.sendOnce(method, pagePath, send);
  }

  private sendOnce(method: string, pagePath: string, { body, as = "json", headers = {} }: Send = {}): Promise<Answer> {
    if (!pagePath.startsWith("/")) throw new Error(`a path must start with "/": ${pagePath}`);
    const payload =
      body === undefined ? undefined : as === "json" ? JSON.stringify(body) : new URLSearchParams(body as Record<string, string>).toString();
    const all: Record<string, string> = {
      Accept: "application/json, text/html;q=0.9, */*;q=0.8",
      ...(payload === undefined
        ? {}
        : {
            "Content-Type": as === "json" ? "application/json" : "application/x-www-form-urlencoded",
            "Content-Length": String(Buffer.byteLength(payload)),
          }),
      ...(this.token !== undefined ? { Authorization: `Bearer ${this.token}` } : {}),
      ...(this.cookies.size > 0 ? { Cookie: [...this.cookies].map(([k, v]) => `${k}=${v}`).join("; ") } : {}),
      ...(method === "GET" ? {} : this.formToken()),
      ...headers,
    };
    return new Promise((resolve, reject) => {
      const req = http.request(
        { host: HOST, port: this.port, method, path: encodeURI(pagePath).replace(/%25/g, "%"), headers: all, agent: false, timeout: TIMEOUT_MS },
        (res) => {
          const chunks: Buffer[] = [];
          let size = 0;
          res.on("data", (c: Buffer) => {
            size += c.length;
            if (size <= MAX_BYTES) chunks.push(c);
          });
          res.on("error", reject);
          res.on("end", () => {
            this.keepCookies(res.headers["set-cookie"]);
            const text = Buffer.concat(chunks).toString("utf-8");
            const type = String(res.headers["content-type"] ?? "");
            let json: unknown;
            if (/json/i.test(type) || /^\s*[[{]/.test(text)) {
              try {
                json = JSON.parse(text);
              } catch {
                // not JSON after all; the text is still there
              }
            }
            resolve({ status: res.statusCode ?? 0, type, text, headers: res.headers, ...(json === undefined ? {} : { json }) });
          });
        }
      );
      req.on("timeout", () => req.destroy(new Error(`no answer from ${method} ${pagePath} in ${TIMEOUT_MS / 1000} s`)));
      req.on("error", reject);
      req.end(payload);
    });
  }

  /** The app's own protection against other sites: a real visitor's browser sends this too. */
  private formToken(): Record<string, string> {
    const value = [...this.cookies].find(([k]) => /csrf|xsrf/i.test(k))?.[1];
    return value ? { "X-CSRFToken": value, "X-XSRF-TOKEN": decodeURIComponent(value) } : {};
  }

  private keepCookies(lines: string[] = []): void {
    for (const line of lines) {
      const [pair, ...attributes] = line.split(";");
      const at = pair.indexOf("=");
      if (at < 1) continue;
      const [name, value] = [pair.slice(0, at).trim(), pair.slice(at + 1).trim()];
      const gone = !value || attributes.some((a) => /^\s*max-age=(?:0|-)/i.test(a) || (/^\s*expires=/i.test(a) && Date.parse(a.split("=")[1]) < Date.now()));
      if (gone) this.cookies.delete(name);
      else this.cookies.set(name, value);
    }
  }
}

function field(json: unknown, dotted: string): unknown {
  return dotted.split(".").reduce<unknown>((v, k) => (typeof v === "object" && v !== null ? (v as Record<string, unknown>)[k] : undefined), json);
}

/** Logs a test user in. Throws with the reason, never with the password. */
export async function logIn(name: string, port: number, login: LoginConfig, user: Record<string, string>): Promise<Visitor> {
  const v = new Visitor(name, port);
  const body: Record<string, string> = Object.fromEntries(
    Object.entries(login.body).map(([k, t]) => [
      k,
      t.replace(/\{(\w+)\}/g, (_, f: string) => {
        if (user[f] === undefined) throw new Error(`login.body uses {${f}}, but users.${name} has no "${f}"`);
        return user[f];
      }),
    ])
  );
  if (login.page) Object.assign(body, { ...hiddenFields((await v.send("GET", login.page)).text, Object.keys(login.body)), ...body });
  const before = JSON.stringify([...v.cookies]);
  const [method, ...rest] = login.request.split(" ");
  const res = await v.send(method, rest.join(" "), { body, as: login.send });
  v.welcome = res;
  if (login.token) {
    const token = field(res.json, login.token);
    if (typeof token !== "string" || !token) throw new Error(`login as ${name} failed: no "${login.token}" in the answer (status ${res.status})`);
    v.token = token;
  } else if (res.status >= 400 || JSON.stringify([...v.cookies]) === before) {
    throw new Error(`login as ${name} failed: status ${res.status}${res.status < 400 ? ", and no cookie was set" : ""}`);
  }
  return v;
}
