// DevBuddy's tracing for one start of a Node app, loaded through NODE_OPTIONS=--require. It records requests
// and database calls with OpenTelemetry and appends them to DevBuddy's own trace file, the same file and
// format the Java agent writes. Only the fields DevBuddy's rules read are written: never SQL text, values,
// headers or addresses. The app's files are not changed. If anything here fails, the app starts without tracing.
"use strict";

const fs = require("fs");
const path = require("path");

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
    if (a["db.query.text"] || a["db.statement"]) out.push(attribute("db.system.name", system)); // text looked at, never written
    else kind = 1; // opening a connection is not a database call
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

function start() {
  if (tracesItself()) return note("own");
  const { NodeTracerProvider, BatchSpanProcessor, ParentBasedSampler, TraceIdRatioBasedSampler } = require("@opentelemetry/sdk-trace-node");
  const { registerInstrumentations } = require("@opentelemetry/instrumentation");
  const provider = new NodeTracerProvider({
    sampler: new ParentBasedSampler({ root: new TraceIdRatioBasedSampler(Number(env.DEVBUDDY_TRACE_SAMPLE)) }),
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
  registerInstrumentations({
    tracerProvider: provider,
    instrumentations: [].concat(
      load("http", "HttpInstrumentation"),
      load("express", "ExpressInstrumentation", { ignoreLayersType: ["middleware", "router", "request_handler"] }),
      load("koa", "KoaInstrumentation"),
      load("undici", "UndiciInstrumentation"),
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
