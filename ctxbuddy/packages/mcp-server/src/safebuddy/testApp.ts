import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { appEnv, installCommand, localScript } from "../appRun.js";
import { traceable } from "../traceRun.js";
import { runCommand, startSession } from "./appSession.js";
import type { SafeConfig } from "./config.js";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const NODE_GUARD = pathToFileURL(path.join(HERE, "netGuard.js")).href;
const PYTHON_GUARD_DIR = path.join(HERE, "..", "..", "python-guard");

/** All the app sees of this computer. DATABASE_URL and every other setting must come from safebuddy.yml. */
const PASSED =
  /^(?:PATH|PATHEXT|SYSTEMROOT|SYSTEMDRIVE|WINDIR|COMSPEC|TEMP|TMP|TMPDIR|HOME|HOMEDRIVE|HOMEPATH|USERPROFILE|APPDATA|LOCALAPPDATA|PROGRAMFILES.*|PROGRAMDATA|NUMBER_OF_PROCESSORS|PROCESSOR_ARCHITECTURE|OS|LANG|LC_.*|SHELL|USER|USERNAME)$/i;

const PACKAGE_MANAGER = /[\\/](?:npm|npx|yarn|pnpm|corepack)[^\\/]*(?:[\\/]|$)/i;

/** The tables of an SQLite file, or null when it cannot be read. */
async function tablesOf(file: string): Promise<string | null> {
  try {
    const { DatabaseSync } = await import("node:sqlite");
    const db = new DatabaseSync(file, { readOnly: true });
    try {
      return JSON.stringify(db.prepare("SELECT type, name, sql FROM sqlite_master ORDER BY type, name").all());
    } finally {
      db.close();
    }
  } catch {
    return null; // an older Node, or not an SQLite file
  }
}

/** The app cannot be installed, filled or started. In a proof, that is what the fix broke. */
export class DoesNotRun extends Error {}

/** The user's app, started from a temporary copy with test data. */
export class TestApp {
  private stop?: () => Promise<void>;
  /** The app runs on data that another version was filled with. */
  sharesData = false;
  /** What the app itself printed. */
  output = "";

  private constructor(
    readonly cfg: SafeConfig,
    readonly dir: string,
    private readonly say: (line: string) => void,
    private readonly runs = true
  ) {}

  get port(): number {
    return this.cfg.app.port;
  }

  /** `data`: a filled test database of another version, used instead of this one's own when the tables are the same. */
  static async open(cfg: SafeConfig, dir: string, say: (line: string) => void, data?: string): Promise<TestApp> {
    if (!traceable(cfg.app)) throw new Error("SafeBuddy can only cut off Node and Python apps from the network, so it does not attack other apps yet.");
    const app = new TestApp(cfg, dir, say);
    const install = installCommand(dir);
    if (install) {
      say(`Installing the copy's packages: ${install}`);
      // The only step with a network connection, and without anything from safebuddy.yml.
      if ((await runCommand(install, dir, app.baseEnv(), app.collect)) !== 0) throw new DoesNotRun(`${install} failed:\n${app.tail()}`);
    }
    await app.start(data);
    return app;
  }

  /** What it printed since `listen`. */
  private heard = "";

  /** From now on; the function it returns gives everything printed until then. */
  listen(): () => string {
    this.heard = "";
    return () => this.heard;
  }

  private collect = (text: string): void => {
    this.heard = (this.heard + text).slice(-2_000_000);
    this.output = (this.output + text).slice(-500_000);
  };

  tail(lines = 12): string {
    // The language's own lines would push out the one that says what is wrong; the copy's folder tells nobody anything.
    const all = this.output.trim().replaceAll(this.dir + path.sep, "").split(/\r?\n/);
    return all.filter((l) => !/^\s+at .*(?:node:|node_modules)/.test(l)).slice(-lines).join("\n");
  }

  private baseEnv(): NodeJS.ProcessEnv {
    return Object.fromEntries(Object.entries(appEnv(this.cfg.app)).filter(([k]) => PASSED.test(k)));
  }

  /** For a look at the code only: nothing is started and no file is written, so it may be the user's own folder. */
  static readOnly(cfg: SafeConfig, dir: string): TestApp {
    return new TestApp(cfg, dir, () => {}, false);
  }

  private get guardFile(): string {
    return path.join(path.dirname(this.dir), "safebuddy-guard.txt");
  }

  /** The app's environment: cut off from the network, with the test database. */
  env(): NodeJS.ProcessEnv {
    const { database, env, app } = this.cfg;
    const own = Object.fromEntries(Object.entries(env).map(([k, v]) => [k, v.replaceAll("{copy}", this.dir)]));
    if (database.kind === "url") own[database.variable] = database.url;
    const ports = [app.port, ...(database.kind === "url" ? [Number(new URL(database.url).port) || (/^m/.test(database.url) ? 3306 : 5432)] : [])];
    return {
      ...this.baseEnv(),
      PORT: String(app.port),
      ...own,
      SAFEBUDDY_PORTS: ports.join(","),
      SAFEBUDDY_GUARD_FILE: this.runs ? this.guardFile : "",
      PYTHONDONTWRITEBYTECODE: "1",
      PYTHONIOENCODING: "utf-8",
      PYTHONPATH: [PYTHON_GUARD_DIR, own.PYTHONPATH].filter(Boolean).join(path.delimiter),
      NODE_OPTIONS: `${own.NODE_OPTIONS ?? ""} --import=${NODE_GUARD}`.trim(),
    };
  }

  /** The test database's own files, to see that the app really uses it. */
  databaseStamp(): string | null {
    const { database } = this.cfg;
    if (database.kind !== "file") return null;
    const file = path.join(this.dir, database.file);
    return [file, `${file}-wal`, `${file}-journal`]
      .map((f) => fs.statSync(f, { throwIfNoEntry: false }))
      .map((s) => (s ? `${s.size}:${s.mtimeMs}` : ""))
      .join("|");
  }

  /** The database as `setup` left it: putting it back is much faster than filling it again. */
  get filled(): string {
    return path.join(path.dirname(this.dir), "safebuddy-filled.db");
  }

  private async start(data?: string): Promise<void> {
    const { app, setup, database } = this.cfg;
    const file = database.kind === "file" ? path.join(this.dir, database.file) : null;
    if (file && fs.existsSync(this.filled)) {
      for (const f of [file, `${file}-wal`, `${file}-shm`, `${file}-journal`]) fs.rmSync(f, { force: true, maxRetries: 10, retryDelay: 100 });
      fs.copyFileSync(this.filled, file);
    } else if (setup) {
      const code = await runCommand(localScript(setup, this.dir), this.dir, this.env(), this.collect);
      if (code !== 0) throw new DoesNotRun(`setup failed (${setup}):\n${this.tail()}`);
      if (file && fs.existsSync(file)) {
        const tables = data ? await tablesOf(file) : null;
        this.sharesData = data !== undefined && tables !== null && tables === (await tablesOf(data));
        if (this.sharesData) fs.copyFileSync(data!, file);
        fs.copyFileSync(file, this.filled);
      }
    }
    fs.rmSync(this.guardFile, { force: true }); // setup wrote to it too
    try {
      this.stop = await startSession({
        command: localScript(app.command ?? "", this.dir),
        cwd: this.dir,
        env: this.env(),
        health: `http://127.0.0.1:${app.port}${app.healthPath}`,
        readyTimeoutSeconds: app.readyTimeoutSeconds,
        onOutput: this.collect,
      });
    } catch (e) {
      throw new DoesNotRun(`${(e as Error).message}. Last output:\n${this.tail()}`);
    }
    const guarded = fs.existsSync(this.guardFile)
      ? fs.readFileSync(this.guardFile, "utf-8").split("\n").some((l) => l && !PACKAGE_MANAGER.test(l))
      : false;
    if (!guarded) {
      await this.close();
      throw new Error("The network guard did not load in the app, so it could have reached real services. No attack was sent.");
    }
    if (file && !fs.existsSync(file)) {
      await this.close();
      throw new Error(`The app did not create its test database in the copy, so it may use another database. No attack was sent.`);
    }
  }

  /** A clean start: new test data, nobody logged in. */
  async reset(): Promise<void> {
    await this.close();
    await this.start();
  }

  async close(): Promise<void> {
    await this.stop?.();
    this.stop = undefined;
  }

  /** The project's own tests, cut off from the network like the app. */
  async test(): Promise<{ passed: boolean; tail: string } | null> {
    const command = this.cfg.app.testCommand;
    if (!command) return null;
    this.say(`Running the project's tests: ${command}`);
    let out = "";
    const code = await runCommand(localScript(command, this.dir), this.dir, this.env(), (t) => (out = (out + t).slice(-20_000)));
    return { passed: code === 0, tail: out.trim().split(/\r?\n/).slice(-15).join("\n") };
  }
}
