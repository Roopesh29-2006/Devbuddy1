/**
 * Loaded into the user's Node app with `--import` for a few traced requests, after the load test.
 * For requests that carry the x-ctx-trace header it records how often each of the project's own
 * functions and each database query ran, and for how long. Function names and SQL without its
 * values are written; arguments, results and other requests are not touched.
 */
import { AsyncLocalStorage } from "node:async_hooks";
import fs from "node:fs";
import http from "node:http";
import inspector from "node:inspector";
import Module, { createRequire } from "node:module";
import path from "node:path";
import { fileURLToPath } from "node:url";

interface Step {
  name: string;
  file?: string;
  count: number;
  totalMs: number;
  active: number;
  maxActive: number;
}
type AnyFn = (this: unknown, ...args: unknown[]) => unknown;

const outFile = process.env.CTX_TRACE_FILE;
const root = process.env.CTX_TRACE_ROOT;
if (outFile && root) install(outFile, root);

function install(out: string, appRoot: string): void {
  const current = new AsyncLocalStorage<Map<string, Step>>();
  const fold = (p: string) => (process.platform === "win32" ? p.toLowerCase() : p);
  // A project opened through a linked folder is loaded by its real name.
  const bases = [path.resolve(appRoot), fs.realpathSync(appRoot)].map((p) => fold(p + path.sep));
  /** Path inside the project, or null for packages and anything outside it. */
  const own = (file: string): string | null => {
    const full = path.resolve(file);
    const base = bases.find((b) => fold(full).startsWith(b));
    if (!base || /[\\/]node_modules[\\/]/.test(full)) return null;
    return full.slice(base.length).replace(/\\/g, "/");
  };

  function timed(steps: Map<string, Step>, name: string, file: string | undefined, run: (done: () => void) => unknown) {
    const key = `${file ?? ""}#${name}`;
    let step = steps.get(key);
    if (!step) steps.set(key, (step = { name, file, count: 0, totalMs: 0, active: 0, maxActive: 0 }));
    const s = step;
    s.count++;
    s.active++;
    s.maxActive = Math.max(s.maxActive, s.active);
    const from = performance.now();
    let ended = false;
    const done = () => {
      if (ended) return;
      ended = true;
      s.active--;
      s.totalMs += performance.now() - from;
    };
    return run(done);
  }

  const isThenable = (v: unknown): v is Promise<unknown> =>
    typeof v === "object" && v !== null && typeof (v as Promise<unknown>).then === "function";

  function wrap(fn: AnyFn, name: (args: unknown[]) => string, file?: string): AnyFn {
    return new Proxy(fn, {
      apply(target, self, args: unknown[]) {
        const steps = current.getStore();
        if (!steps) return Reflect.apply(target, self, args);
        return timed(steps, name(args), file, (done) => {
          const last = args.length - 1;
          const callback = file === undefined && typeof args[last] === "function" ? (args[last] as AnyFn) : null;
          if (callback) {
            args[last] = function (this: unknown, ...result: unknown[]) {
              done();
              return Reflect.apply(callback, this, result);
            };
          }
          try {
            const result = Reflect.apply(target, self, args);
            if (isThenable(result)) result.then(done, done);
            else if (!callback) done();
            return result;
          } catch (err) {
            done();
            throw err;
          }
        });
      },
    });
  }

  const isClass = (f: unknown) => typeof f === "function" && /^class\b/.test(Function.prototype.toString.call(f));
  /** Express apps and routers are functions too; they are the server, not a step. */
  const isServer = (f: object) => "handle" in f || "stack" in f || "listen" in f;

  function wrapMembers(holder: object, file: string, prefix = ""): void {
    for (const key of Object.getOwnPropertyNames(holder)) {
      const d = Object.getOwnPropertyDescriptor(holder, key);
      if (!d || key === "constructor" || typeof d.value !== "function" || !(d.writable || d.configurable)) continue;
      if (isClass(d.value)) wrapMembers(d.value.prototype, file, `${key}.`);
      else if (!isServer(d.value)) {
        Object.defineProperty(holder, key, { ...d, value: wrap(d.value, () => prefix + key, file) });
      }
    }
  }

  function wrapExports(module: { exports: unknown; filename: string }): void {
    const file = own(module.filename);
    const value = module.exports;
    if (!file || value === null || value === undefined) return;
    if (typeof value === "function") {
      if (isClass(value)) wrapMembers(value.prototype, file, `${value.name}.`);
      else if (!isServer(value)) {
        const name = value.name || path.basename(file).replace(/\.\w+$/, "");
        module.exports = wrap(value as AnyFn, () => name, file);
      }
    } else if (typeof value === "object") {
      wrapMembers(value, file);
      const proto = Object.getPrototypeOf(value);
      if (proto && isClass(proto.constructor)) wrapMembers(proto, file, `${proto.constructor.name}.`);
    }
  }

  const extensions = (Module as unknown as { _extensions: Record<string, (m: never, f: string) => void> })._extensions;
  for (const ext of [".js", ".cjs"]) {
    const load = extensions[ext] ?? extensions[".js"];
    extensions[ext] = (module: never, filename: string) => {
      load(module, filename);
      try {
        wrapExports(module);
      } catch {
        // tracing never breaks the app
      }
    };
  }

  /** SQL without its values, so no user data is written. */
  const sql = (v: unknown): string => {
    const text = typeof v === "string" ? v : String((v as { text?: string; sql?: string })?.text ?? (v as { sql?: string })?.sql ?? "query");
    return text.replace(/'(?:[^']|'')*'/g, "?").replace(/\b\d+(?:\.\d+)?\b/g, "?").replace(/\s+/g, " ").trim().slice(0, 100);
  };
  const patch = (proto: Record<string, unknown> | undefined, names: string[], label: (args: unknown[], self: string) => string) => {
    for (const n of names) {
      if (typeof proto?.[n] === "function") proto[n] = wrap(proto[n] as AnyFn, (args) => label(args, n));
    }
  };
  const require = createRequire(path.join(appRoot, "package.json"));
  const driver = (name: string, apply: (m: any) => void) => {
    try {
      apply(require(name));
    } catch {
      // not used by this project
    }
  };
  driver("pg", (m) => patch(m.Client.prototype, ["query"], (a) => `pg: ${sql(a[0])}`));
  driver("mysql2", (m) => patch(m.Connection.prototype, ["query", "execute"], (a) => `mysql: ${sql(a[0])}`));
  driver("mongodb", (m) => {
    const label = (_: unknown[], op: string) => `mongodb: ${op}`;
    patch(m.Collection.prototype, ["findOne", "insertOne", "insertMany", "updateOne", "updateMany", "deleteOne", "countDocuments"], label);
    patch(m.FindCursor?.prototype, ["toArray", "next"], label);
    patch(m.AggregationCursor?.prototype, ["toArray", "next"], label);
  });
  driver("better-sqlite3", (Database) => {
    const db = new Database(":memory:");
    const proto = Object.getPrototypeOf(db.prepare("select 1"));
    db.close();
    for (const n of ["all", "get", "run"]) {
      const original = proto[n] as AnyFn;
      proto[n] = function (this: { source?: string }, ...args: unknown[]) {
        const steps = current.getStore();
        if (!steps) return Reflect.apply(original, this, args);
        return timed(steps, `sqlite: ${sql(this.source)}`, undefined, (done) => {
          try {
            return Reflect.apply(original, this, args);
          } finally {
            done();
          }
        });
      };
    }
  });

  // Exact call counts of every named project function, also those that are not exported and ES modules.
  let session: inspector.Session | null = null;
  const takeCounts = (): Array<{ name: string; file: string; count: number }> => {
    try {
      if (!session) {
        session = new inspector.Session();
        session.connect();
        session.post("Profiler.enable");
        session.post("Profiler.startPreciseCoverage", { callCount: true, detailed: false });
      }
      const calls: Array<{ name: string; file: string; count: number }> = [];
      session.post("Profiler.takePreciseCoverage", (err, taken) => {
        if (err) return;
        for (const script of taken.result) {
          const file = script.url.startsWith("file:") ? own(fileURLToPath(script.url)) : path.isAbsolute(script.url) ? own(script.url) : null;
          if (!file) continue;
          for (const f of script.functions) {
            const count = f.ranges[0]?.count ?? 0;
            if (f.functionName && count > 0) calls.push({ name: f.functionName, file, count });
          }
        }
      });
      return calls;
    } catch {
      return [];
    }
  };

  const emit = http.Server.prototype.emit;
  http.Server.prototype.emit = function (this: http.Server, event: string, ...args: any[]): boolean {
    const [req, res] = args as [http.IncomingMessage, http.ServerResponse];
    const id = event === "request" ? req.headers["x-ctx-trace"] : undefined;
    if (typeof id !== "string") return Reflect.apply(emit, this, [event, ...args]);
    const steps = new Map<string, Step>();
    takeCounts(); // reset the counters
    const from = performance.now();
    res.once("finish", () => {
      const ms = performance.now() - from;
      const calls = takeCounts().filter((c) => c.count > 1);
      const list = Array.from(steps.values(), ({ active: _, ...s }) => s);
      fs.appendFileSync(out, `${JSON.stringify({ id, status: res.statusCode, ms, steps: list, calls })}\n`);
    });
    return current.run(steps, () => Reflect.apply(emit, this, [event, ...args]) as boolean);
  } as typeof emit;
}
