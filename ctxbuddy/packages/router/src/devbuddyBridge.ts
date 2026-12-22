import { spawn, type ChildProcess } from "node:child_process";
import fs from "node:fs";
import http, { type IncomingMessage, type ServerResponse } from "node:http";
import path from "node:path";
import { fileURLToPath } from "node:url";

/**
 * Runs DevBuddy's own live dashboard (`devbuddy-agent ui`, no API key needed) and shows it inside the
 * combined CTX dashboard, unchanged except for the chat pane.
 *
 * DevBuddy's page server only answers requests whose Host and Origin are its own 127.0.0.1 address
 * and that carry its secret token. So this bridge starts it, reads the token from its first output
 * line, and runs a small proxy on 127.0.0.1 that rewrites Host/Origin and adds the token. The token
 * never reaches the browser. The proxy also adds a stylesheet that hides the chat pane and the
 * "End session" button (the CTX dashboard starts and stops DevBuddy instead).
 */

export const DEFAULT_DEVBUDDY_UI_PORT = 4101;
export const DEFAULT_DEVBUDDY_PROXY_PORT = 4102;
const TOKEN_HEADER = "x-devbuddy-token";
const START_TIMEOUT_MS = 60_000;

/** Hides DevBuddy's chat; everything else (telemetry, flow, levels, math, proof cards, report) stays. */
export const HIDE_CHAT_CSS = `
.panes > .pane.chat { display: none !important; }
.panes { grid-template-columns: minmax(0, 1fr) !important; display: block !important; }
.panes > .pane.results { width: 100% !important; max-width: none !important; }
#end-chat { display: none !important; }
`;

/**
 * Runs first on the page: DevBuddy's page reads its token from sessionStorage, and the proxy replaces
 * whatever the page sends with the real one, so a placeholder is enough.
 */
const TOKEN_PLACEHOLDER_JS = `try{sessionStorage.setItem("devbuddy-token","via-ctx-proxy")}catch(e){}`;

export function locateDevBuddyJar(env: NodeJS.ProcessEnv = process.env): string | null {
  const here = path.dirname(fileURLToPath(import.meta.url));
  const candidates = [
    env.DEVBUDDY_JAR,
    // packages/router/dist -> repo root -> ../devbuddy
    path.resolve(here, "../../../../devbuddy/agent/target/devbuddy-agent.jar"),
    path.resolve(process.cwd(), "../devbuddy/agent/target/devbuddy-agent.jar"),
    // CTXbuddy as a folder inside the DevBuddy repo
    path.resolve(here, "../../../../agent/target/devbuddy-agent.jar"),
  ].filter((c): c is string => !!c && c.trim() !== "");
  for (const c of candidates) {
    try {
      if (fs.statSync(c).isFile()) return c;
    } catch {
      /* next */
    }
  }
  return null;
}

/** Same rule as the MCP bridge: DevBuddy hides *KEY* variables from git but keeps GIT_CONFIG_COUNT. */
function devbuddyEnv(env: NodeJS.ProcessEnv): NodeJS.ProcessEnv {
  const out: NodeJS.ProcessEnv = {};
  for (const [k, v] of Object.entries(env)) {
    if (/^GIT_CONFIG_(COUNT|KEY_\d+|VALUE_\d+)$/i.test(k)) continue;
    out[k] = v;
  }
  return out;
}

/** The page link DevBuddy prints: "DevBuddy page: http://127.0.0.1:<port>/#<token>". */
export function parsePageLink(line: string): { port: number; token: string } | null {
  const m = /http:\/\/127\.0\.0\.1:(\d{2,5})\/#([A-Za-z0-9_-]{16,})/.exec(line);
  return m ? { port: Number(m[1]), token: m[2] } : null;
}

/**
 * Adds the hide-chat stylesheet and the token placeholder to DevBuddy's index.html. DevBuddy's
 * content-security policy allows only same-origin files (no inline code), so both are files the
 * proxy serves itself under /__ctx/. The script is not deferred, so it runs before DevBuddy's own.
 */
export function injectIntoPage(html: string): string {
  const head = `<link rel="stylesheet" href="/__ctx/hide-chat.css"><script src="/__ctx/token.js"></script>`;
  return /<head[^>]*>/i.test(html) ? html.replace(/<head[^>]*>/i, (m) => m + head) : head + html;
}

/** DevBuddy's CSP with framing allowed for this machine's pages only (everything else unchanged). */
export function allowLocalFraming(csp: string): string {
  const fa = "frame-ancestors http://localhost:* http://127.0.0.1:*";
  return /frame-ancestors[^;]*/i.test(csp) ? csp.replace(/frame-ancestors[^;]*/i, fa) : `${csp}; ${fa}`;
}

function fixHeaders(h: http.IncomingHttpHeaders): http.OutgoingHttpHeaders {
  const out: http.OutgoingHttpHeaders = { ...h };
  delete out["x-frame-options"];
  if (typeof out["content-security-policy"] === "string") {
    out["content-security-policy"] = allowLocalFraming(out["content-security-policy"]);
  }
  return out;
}

export type DevBuddyState = "stopped" | "starting" | "running" | "failed";

export interface DevBuddyStatus {
  state: DevBuddyState;
  jarFound: boolean;
  /** Where the browser opens DevBuddy's dashboard (the proxy). */
  url: string | null;
  note?: string;
  lastLines: string[];
}

export class DevBuddyBridge {
  private child: ChildProcess | null = null;
  private proxy: http.Server | null = null;
  private target: { port: number; token: string } | null = null;
  private state: DevBuddyState = "stopped";
  private note: string | undefined;
  private lines: string[] = [];
  private starting: Promise<DevBuddyStatus> | null = null;

  constructor(
    private readonly opts: {
      uiPort?: number;
      proxyPort?: number;
      jar?: () => string | null;
      javaCmd?: string;
      /** Tests: the arguments before DevBuddy's own (in place of "-jar <jar>"). */
      launchArgs?: (jar: string) => string[];
    } = {}
  ) {}

  private get proxyPort(): number {
    return this.opts.proxyPort ?? Number(process.env.DEVBUDDY_PROXY_PORT ?? DEFAULT_DEVBUDDY_PROXY_PORT);
  }

  private get uiPort(): number {
    return this.opts.uiPort ?? Number(process.env.DEVBUDDY_UI_PORT ?? DEFAULT_DEVBUDDY_UI_PORT);
  }

  status(): DevBuddyStatus {
    const jar = (this.opts.jar ?? locateDevBuddyJar)();
    return {
      state: this.state,
      jarFound: !!jar,
      url: this.state === "running" ? `http://127.0.0.1:${this.proxyPort}/` : null,
      note: this.note,
      lastLines: this.lines.slice(-12),
    };
  }

  /** Starts DevBuddy's dashboard and the proxy; resolves once the page answers. Safe to call twice. */
  start(): Promise<DevBuddyStatus> {
    if (this.state === "running") return Promise.resolve(this.status());
    if (this.starting) return this.starting;
    this.starting = this.doStart().finally(() => {
      this.starting = null;
    });
    return this.starting;
  }

  private async doStart(): Promise<DevBuddyStatus> {
    const jar = (this.opts.jar ?? locateDevBuddyJar)();
    if (!jar) {
      this.state = "failed";
      this.note =
        "DevBuddy is not built. Build it next to CTXbuddy (../devbuddy: runner/mvnw -f runner/pom.xml install, then agent/mvnw -f agent/pom.xml package) or set DEVBUDDY_JAR.";
      return this.status();
    }
    this.state = "starting";
    this.note = undefined;
    this.lines = [];
    const child = spawn(this.opts.javaCmd ?? process.env.DEVBUDDY_JAVA ?? "java",
      [...(this.opts.launchArgs ? this.opts.launchArgs(jar) : ["-jar", jar]), "ui", "--no-browser", "--port", String(this.uiPort)], {
        env: devbuddyEnv(process.env),
        stdio: ["ignore", "pipe", "pipe"],
        windowsHide: true,
      });
    this.child = child;
    const killOnExit = () => child.kill();
    process.once("exit", killOnExit);
    child.once("exit", () => process.removeListener("exit", killOnExit));

    const linked = new Promise<{ port: number; token: string }>((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error("DevBuddy did not start within 60 s")), START_TIMEOUT_MS);
      const onData = (chunk: Buffer) => {
        for (const raw of String(chunk).split(/\r?\n/)) {
          if (!raw.trim()) continue;
          const link = parsePageLink(raw);
          // Keep the output for the status view, without the token.
          this.lines.push(raw.replace(/#[A-Za-z0-9_-]{16,}/, "#<token>"));
          if (this.lines.length > 200) this.lines.splice(0, this.lines.length - 200);
          if (link) {
            clearTimeout(timer);
            resolve(link);
          }
        }
      };
      child.stdout?.on("data", onData);
      child.stderr?.on("data", onData);
      child.on("error", (e) => {
        clearTimeout(timer);
        reject(new Error(`could not start java: ${e.message}`));
      });
      child.on("exit", (code) => {
        clearTimeout(timer);
        reject(new Error(`DevBuddy stopped (exit ${code})`));
      });
    });

    child.on("exit", (code) => {
      if (this.child === child) {
        this.child = null;
        this.target = null;
        if (this.state !== "stopped") {
          this.state = "failed";
          this.note = `DevBuddy stopped (exit ${code}).`;
        }
        this.closeProxy();
      }
    });

    try {
      this.target = await linked;
      await this.openProxy();
      this.state = "running";
    } catch (e) {
      this.state = "failed";
      this.note = (e as Error).message;
      this.child?.kill();
      this.child = null;
      this.closeProxy();
    }
    return this.status();
  }

  async stop(): Promise<DevBuddyStatus> {
    this.state = "stopped";
    this.note = undefined;
    const c = this.child;
    this.child = null;
    this.target = null;
    this.closeProxy();
    if (c && c.exitCode === null) {
      c.kill();
    }
    return this.status();
  }

  private closeProxy(): void {
    this.proxy?.close();
    this.proxy?.closeAllConnections?.();
    this.proxy = null;
  }

  private openProxy(): Promise<void> {
    const server = http.createServer((req, res) => this.forward(req, res));
    this.proxy = server;
    return new Promise((resolve, reject) => {
      server.once("error", reject);
      server.listen(this.proxyPort, "127.0.0.1", () => resolve());
    });
  }

  private forward(req: IncomingMessage, res: ServerResponse): void {
    const t = this.target;
    if (!t) {
      res.writeHead(503, { "Content-Type": "text/plain" });
      res.end("DevBuddy is not running");
      return;
    }
    // The proxy itself only serves this machine's browser, like DevBuddy's own server.
    const host = (req.headers.host ?? "").toLowerCase();
    if (host !== `127.0.0.1:${this.proxyPort}` && host !== `localhost:${this.proxyPort}`) {
      res.writeHead(403);
      res.end();
      return;
    }
    if (req.method === "GET" && (req.url === "/__ctx/hide-chat.css" || req.url === "/__ctx/token.js")) {
      const css = req.url.endsWith(".css");
      res.writeHead(200, {
        "Content-Type": css ? "text/css; charset=utf-8" : "text/javascript; charset=utf-8",
        "Cache-Control": "no-store",
        "X-Content-Type-Options": "nosniff",
      });
      res.end(css ? HIDE_CHAT_CSS : TOKEN_PLACEHOLDER_JS);
      return;
    }
    const headers: http.OutgoingHttpHeaders = { ...req.headers };
    headers.host = `127.0.0.1:${t.port}`;
    if (headers.origin) headers.origin = `http://127.0.0.1:${t.port}`;
    delete headers.referer;
    delete headers["accept-encoding"]; // keep index.html plain so the stylesheet can be added
    headers[TOKEN_HEADER] = t.token;

    const isPage = req.method === "GET" && (req.url === "/" || req.url?.startsWith("/index.html") || req.url?.startsWith("/?"));
    const up = http.request(
      { host: "127.0.0.1", port: t.port, method: req.method, path: req.url, headers },
      (upRes) => {
        if (isPage && (upRes.headers["content-type"] ?? "").includes("text/html")) {
          const chunks: Buffer[] = [];
          upRes.on("data", (c: Buffer) => chunks.push(c));
          upRes.on("end", () => {
            const body = Buffer.from(injectIntoPage(Buffer.concat(chunks).toString("utf-8")), "utf-8");
            const h = { ...fixHeaders(upRes.headers), "content-length": String(body.length) };
            delete h["transfer-encoding"];
            res.writeHead(upRes.statusCode ?? 502, h);
            res.end(body);
          });
          return;
        }
        res.writeHead(upRes.statusCode ?? 502, fixHeaders(upRes.headers));
        upRes.pipe(res); // streams (/events, /telemetry) pass through as they come
      }
    );
    up.on("error", () => {
      if (!res.headersSent) res.writeHead(502);
      res.end();
    });
    req.pipe(up);
    res.on("close", () => up.destroy());
  }
}
