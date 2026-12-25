// DevBuddy's tracing for one start of a Node app, loaded through NODE_OPTIONS=--require. It records requests
// and database calls with OpenTelemetry and appends them to DevBuddy's own trace file, the same file and
// format the Java agent writes. Only the fields DevBuddy's rules read are written: never SQL text, values,
// headers or addresses. The app's files are not changed. If anything here fails, the app starts without tracing.
"use strict";

const fs = require("fs");
const path = require("path");
const calls = require("./devbuddy-calls.cjs");

const env = process.env;
const SERVICE = "angio-target"; // the name the Java agent uses

function note(text) {
  try {
    fs.appendFileSync(env.DEVBUDDY_TRACE_STATUS, text + "\n");
  } catch (e) {
    // DevBuddy then says that it could not tell
  }
}

/** npm, yarn and the like only start the app: they are not the app. */
function isLauncher() {
  const main = (process.argv[1] || "").replace(/\\/g, "/");
  return /\/(npm|npm-cli|npm-prefix|npx|npx-cli|pnpm|yarn|corepack)(\.c?js)?$/.test(main) || /\/node_modules\/nodemon\//.test(main);
}

function attribute(key, value) {
  return { key: key, value: { stringValue: String(value) } };
}

function nanos(t) {
  return (BigInt(t[0]) * 1000000000n + BigInt(t[1])).toString();
}

function convert(span) {
  const a = span.attributes || {};
  let kind = span.kind + 1; // OTLP numbers
  const out = [];
  const method = a["http.request.method"] || a["http.method"];
  if (method) {
    out.push(attribute("http.request.method", method));
    const route = a["http.route"];
    if (route) out.push(attribute("http.route", route));
    else if (kind === 2) out.push(attribute("url.path", String(a["url.path"] || a["http.target"] || "").split("?")[0]));
  }
  const system = a["db.system.name"] || a["db.system"];
  if (system) {
    const text = a["db.query.text"] || a["db.statement"];
    if (text) { // looked at, never written
      out.push(attribute("db.system.name", system));
      try {
        out.push(attribute("devbuddy.query", calls.fingerprint(text)));
      } catch (e) {
        // the call still counts
      }
    } else kind = 1; // opening a connection is not a database call
  }
  const parent = (span.parentSpanContext && span.parentSpanContext.spanId) || span.parentSpanId || "";
  const c = span.spanContext();
  return {
    traceId: c.traceId, spanId: c.spanId, parentSpanId: parent, kind: kind,
    startTimeUnixNano: nanos(span.startTime), endTimeUnixNano: nanos(span.endTime), attributes: out,
  };
}

class FileExporter {
  export(spans, done) {
    const line = JSON.stringify({ resourceSpans: [{ resource: { attributes: [attribute("service.name", SERVICE)] }, scopeSpans: [{ spans: spans.map(convert) }] }] }) + "\n";
    fs.appendFile(env.DEVBUDDY_TRACE_FILE, line, err => done({ code: err ? 1 : 0 }));
  }
  shutdown() { return Promise.resolve(); }
  forceFlush() { return Promise.resolve(); }
}

/** The app traces itself: a second copy would mix with it. */
function tracesItself() {
  try {
    require.resolve("@opentelemetry/api", { paths: [process.cwd()] });
    require.resolve("@opentelemetry/sdk-trace-base", { paths: [process.cwd()] });
    return true;
  } catch (e) {
    return false;
  }
}

function usesImport() {
  if (/\.mjs$/.test(process.argv[1] || "")) return true;
  try {
    return JSON.parse(fs.readFileSync(path.join(process.cwd(), "package.json"), "utf8")).type === "module";
  } catch (e) {
    return false;
  }
}

/** Traces the first 20 requests of every page after DevBuddy says a check begins, then the normal share. */
class FirstThenShare {
  constructor(share) {
    this.share = share;
    this.seen = null; // until the first check begins: the normal share only
    this.round = 0;
    this.looked = 0;
  }

  shouldSample(context, traceId, name, kind, attributes, links) {
    const path = attributes["url.path"] || attributes["http.target"];
    if (kind === 1 && path && this.isFirst((attributes["http.request.method"] || attributes["http.method"]) + " " + path.split("?")[0])) {
      return { decision: 2 }; // record and sample
    }
    return this.share.shouldSample(context, traceId, name, kind, attributes, links);
  }

  isFirst(page) {
    const now = Date.now();
    if (now - this.looked >= 100) {
      this.looked = now;
      const s = fs.statSync(env.DEVBUDDY_TRACE_ROUND, { throwIfNoEntry: false });
      if (s && s.mtimeMs !== this.round) {
        this.round = s.mtimeMs;
        this.seen = new Map();
      }
    }
    if (!this.seen) return false;
    const n = this.seen.get(page) || 0;
    if (n >= 20 || (n === 0 && this.seen.size >= 1000)) return false;
    this.seen.set(page, n + 1);
    return true;
  }

  toString() { return "FirstThenShare"; }
}

/** Notes which router is mounted where while the app builds itself, and writes the full page list for DevBuddy. */
function listPages(lib) {
  const apps = [];
  const mounted = new Set();
  const parts = new WeakMap(); // router or app -> what was added to it, in order
  let timer = null;

  const add = (to, part) => {
    if (!parts.has(to)) parts.set(to, []);
    parts.get(to).push(part);
    clearTimeout(timer);
    timer = setTimeout(write, 100);
    timer.unref();
  };
  const strings = p => (Array.isArray(p) ? p : [p]).filter(x => typeof x === "string");
  const routerOf = app => {
    if (app._router) return app._router;
    try {
      return app.router; // Express 5; Express 4 refuses this
    } catch (e) {
      return null;
    }
  };

  function walk(router, prefix, out, depth) {
    if (!router || depth > 20) return;
    for (const part of parts.get(router) || []) {
      const paths = strings(part.path);
      if (part.route && paths.length === 0) out.leftOut++; // a regular expression
      for (const p of paths) {
        const here = p === "/" ? prefix : prefix + p;
        if (part.route) {
          const m = part.route.methods || {};
          const methods = m._all ? ["GET", "POST", "PUT", "PATCH", "DELETE"] : Object.keys(m).map(x => x.toUpperCase());
          const last = (part.route.stack || []).slice(-1)[0];
          const name = last && last.name && !last.name.startsWith("<") ? last.name : "";
          out.pages.push({ methods: methods, path: here.replace(/\/{2,}/g, "/") || "/", name: name });
        } else {
          walk(part.app ? routerOf(part.app) : part.router, here, out, depth + 1);
          if (part.app) walk(part.app, here, out, depth + 1);
        }
      }
    }
  }

  function write() {
    try {
      const out = { pages: [], leftOut: 0 };
      for (const app of apps) {
        if (mounted.has(app)) continue;
        walk(routerOf(app), "", out, 0);
        walk(app, "", out, 0); // apps mounted in this app
      }
      fs.writeFileSync(env.DEVBUDDY_TRACE_PAGES + ".tmp", JSON.stringify(out));
      fs.renameSync(env.DEVBUDDY_TRACE_PAGES + ".tmp", env.DEVBUDDY_TRACE_PAGES);
    } catch (e) {
      note("failed pages");
    }
  }

  const wrap = (on, name, after) => {
    const original = on[name];
    on[name] = function () {
      const result = original.apply(this, arguments);
      try {
        after(this, Array.from(arguments), result);
      } catch (e) {
        // the page list is then incomplete; the app is not disturbed
      }
      return result;
    };
  };
  const split = args => {
    const first = [args[0]].flat(Infinity)[0];
    const path = typeof first === "function" ? "/" : args.shift();
    return { path: path, added: args.flat(Infinity) };
  };
  const isApp = f => typeof f === "function" && typeof f.handle === "function" && typeof f.set === "function";

  function watch(express) {
    const router = typeof (express.Router.prototype || {}).route === "function" ? express.Router.prototype : express.Router;
    wrap(router, "route", (self, args, route) => add(self, { path: args[0], route: route }));
    wrap(router, "use", (self, args) => {
      const s = split(args);
      for (const f of s.added) if (f && parts.has(f) || f && f.stack && f.handle) add(self, { path: s.path, router: f });
    });
    wrap(express.application, "use", (self, args) => {
      const s = split(args);
      for (const f of s.added) {
        if (isApp(f)) {
          mounted.add(f);
          add(self, { path: s.path, app: f });
        }
      }
    });
    wrap(express.application, "init", self => apps.push(self));
  }

  class PageList extends lib.InstrumentationBase {
    constructor() { super("devbuddy-pages", "1.0.0", {}); }

    init() {
      return new lib.InstrumentationNodeModuleDefinition("express", [">=4.0.0 <6"], m => {
        try {
          watch(m[Symbol.toStringTag] === "Module" ? m.default : m);
        } catch (e) {
          note("failed pages");
        }
        return m;
      });
    }
  }
  return new PageList();
}

function start() {
  if (tracesItself()) return note("own");
  const { NodeTracerProvider, BatchSpanProcessor, ParentBasedSampler, TraceIdRatioBasedSampler } = require("@opentelemetry/sdk-trace-node");
  const lib = require("@opentelemetry/instrumentation");
  const provider = new NodeTracerProvider({
    sampler: new ParentBasedSampler({ root: new FirstThenShare(new TraceIdRatioBasedSampler(Number(env.DEVBUDDY_TRACE_SAMPLE))) }),
    spanProcessors: [new BatchSpanProcessor(new FileExporter(), {
      maxQueueSize: 200000, scheduledDelayMillis: 500, maxExportBatchSize: 4096,
    })],
  });
  provider.register();
  const load = (name, cls, config) => {
    try {
      return [new (require("@opentelemetry/instrumentation-" + name)[cls])(config)];
    } catch (e) {
      note("failed " + name);
      return [];
    }
  };
  lib.registerInstrumentations({
    tracerProvider: provider,
    instrumentations: [].concat(
      listPages(lib),
      load("http", "HttpInstrumentation"),
      load("express", "ExpressInstrumentation", { ignoreLayersType: ["middleware", "router", "request_handler"] }),
      load("pg", "PgInstrumentation"),
      load("mysql", "MySQLInstrumentation"),
      load("mysql2", "MySQL2Instrumentation"),
      load("mongodb", "MongoDBInstrumentation"),
      load("ioredis", "IORedisInstrumentation"),
      load("redis", "RedisInstrumentation")),
  });
  if (usesImport()) {
    const { pathToFileURL } = require("url");
    require("module").register("@opentelemetry/instrumentation/hook.mjs", pathToFileURL(__filename));
    note("import");
  }
  note("ready");
}

if (env.DEVBUDDY_TRACE_FILE && env.DEVBUDDY_TRACE_STATUS && require("worker_threads").isMainThread && !isLauncher()) {
  try {
    start();
  } catch (e) {
    note("failed setup " + (e && e.name));
  }
}
