import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { ContextCompiler } from "./compiler.js";
import { RepoWatcher, type WatcherStatus } from "./watcher.js";

test("ContextCompiler indexes TypeScript files, ranks with PageRank, and packs 3 tiers", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-compile-test-"));
  try {
    await fs.mkdir(path.join(tmpDir, "src"), { recursive: true });

    await fs.writeFile(
      path.join(tmpDir, "src", "types.ts"),
      `export interface Session {
  userId: string;
  expiresAt: number;
}

export interface AuthError {
  code: string;
  message: string;
  status: number;
}
`
    );

    await fs.writeFile(
      path.join(tmpDir, "src", "jwt.ts"),
      `import type { Session } from "./types.js";

/** Verifies a refresh token and returns the decoded session. */
export function verifyRefreshToken(token: string): Session {
  if (!token.startsWith("ref_")) {
    throw new Error("Invalid refresh token");
  }
  return { userId: "u_123", expiresAt: Date.now() + 3600_000 };
}

export function unusedHelper(x: number): number {
  return x * 2 + 42;
}
`
    );

    await fs.writeFile(
      path.join(tmpDir, "src", "authController.ts"),
      `import { verifyRefreshToken } from "./jwt.js";
import type { AuthError, Session } from "./types.js";

export function handleRefreshRequest(token: string): Session | AuthError {
  try {
    return verifyRefreshToken(token);
  } catch {
    return { code: "TOKEN_EXPIRED", message: "Refresh failed", status: 401 };
  }
}
`
    );

    const compiler = new ContextCompiler();
    const result = await compiler.compile(tmpDir, {
      task: "Fix verifyRefreshToken expiration handling",
      tokenBudget: 1200,
    });

    assert.ok(result.items.length >= 2, "Should select relevant symbols");
    assert.ok(result.usedTokens <= 1200, "Must respect tokenBudget");
    assert.ok(
      result.items.some((i) => i.name === "verifyRefreshToken" && i.tier === 1),
      "Seed symbol verifyRefreshToken should be Tier 1 Full Body"
    );
    assert.ok(
      result.metrics.complexityScore >= 0 && result.metrics.complexityScore <= 1,
      "Complexity score must be normalized between 0 and 1"
    );

    const expanded = await compiler.expandSymbol(tmpDir, "handleRefreshRequest");
    assert.ok(expanded !== null, "expandSymbol should find handleRefreshRequest");
    assert.ok(expanded.body.includes("verifyRefreshToken"));
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test("ContextCompiler incrementally re-parses only modified files and picks up new symbols", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-incremental-"));
  try {
    await fs.mkdir(path.join(tmpDir, "src"), { recursive: true });
    await fs.writeFile(
      path.join(tmpDir, "src", "a.ts"),
      "export function alpha(): number { return 1; }\n"
    );
    await fs.writeFile(
      path.join(tmpDir, "src", "b.ts"),
      "export function beta(): number { return 2; }\n"
    );
    await fs.writeFile(
      path.join(tmpDir, "src", "c.ts"),
      "export function gamma(): number { return 3; }\n"
    );

    const compiler = new ContextCompiler();
    await compiler.indexRepo(tmpDir);
    assert.equal(compiler.lastIncrementalStats.parsedFiles, 3);
    assert.equal(compiler.lastIncrementalStats.cachedFiles, 0);

    // Modify only src/b.ts with a new symbol and updated mtime
    const bPath = path.join(tmpDir, "src", "b.ts");
    await fs.writeFile(
      bPath,
      [
        "export function beta(): number { return 2; }",
        "export function betaEnhanced(x: number): number { return x * 10; }",
      ].join("\n")
    );
    const future = new Date(Date.now() + 2000);
    await fs.utimes(bPath, future, future);

    await compiler.indexRepo(tmpDir);
    assert.equal(compiler.lastIncrementalStats.parsedFiles, 1);
    assert.ok(
      compiler.lastIncrementalStats.cachedFiles >= 2,
      `expected >= 2 cached files, got ${compiler.lastIncrementalStats.cachedFiles}`
    );
    assert.equal(compiler.lastIncrementalStats.removedFiles, 0);

    const newSym = await compiler.expandSymbol(tmpDir, "betaEnhanced");
    assert.ok(newSym !== null, "Should discover newly added betaEnhanced symbol");
    assert.ok(newSym.body.includes("x * 10"));
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test("RepoWatcher detects a modified TypeScript file, increments reindexCount, and closes cleanly", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-watcher-"));
  const compiler = new ContextCompiler();
  let watcher: RepoWatcher | null = null;

  try {
    await fs.mkdir(path.join(tmpDir, "src"), { recursive: true });
    await fs.writeFile(
      path.join(tmpDir, "src", "main.ts"),
      "export function boot(): string { return 'ready'; }\n"
    );
    await compiler.indexRepo(tmpDir);

    let resolveReindex!: (status: WatcherStatus) => void;
    const reindexedPromise = new Promise<WatcherStatus>((resolve) => {
      resolveReindex = resolve;
    });

    watcher = new RepoWatcher(compiler, tmpDir, {
      debounceMs: 80,
      onReindex: (status) => resolveReindex(status),
    });

    const initialStatus = watcher.start();
    assert.equal(initialStatus.watching, true);
    assert.equal(initialStatus.reindexCount, 0);

    // Trigger file change with a new symbol
    await fs.writeFile(
      path.join(tmpDir, "src", "liveUpdate.ts"),
      "export function liveDetectedSymbol(): boolean { return true; }\n"
    );

    let timeoutId: NodeJS.Timeout | undefined;
    const updated = await Promise.race([
      reindexedPromise,
      new Promise<never>((_, reject) => {
        timeoutId = setTimeout(
          () => reject(new Error("RepoWatcher timed out waiting for reindex")),
          4000
        );
      }),
    ]).finally(() => {
      if (timeoutId) clearTimeout(timeoutId);
    });

    assert.ok(updated.reindexCount >= 1);
    assert.ok(updated.lastIndexedAt !== null);
    assert.ok(updated.lastChangedFile?.endsWith("liveUpdate.ts"));

    const sym = await compiler.expandSymbol(tmpDir, "liveDetectedSymbol");
    assert.ok(sym !== null, "Watcher reindex should register liveDetectedSymbol");

    watcher.close();
    assert.equal(watcher.getStatus().watching, false);
  } finally {
    watcher?.close();
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test("ContextCompiler respects .ctxignore directory, exact, and glob exclusions", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-ignore-"));
  try {
    await fs.mkdir(path.join(tmpDir, "src"), { recursive: true });
    await fs.mkdir(path.join(tmpDir, "benchmarks", "fixtures"), {
      recursive: true,
    });
    await fs.mkdir(path.join(tmpDir, "generated", "nested"), {
      recursive: true,
    });

    await fs.writeFile(
      path.join(tmpDir, ".ctxignore"),
      [
        "# Comment line",
        "",
        "benchmarks/fixtures/",
        "*.spec.ts",
        "generated/**",
        "src/secret.ts",
      ].join("\n")
    );

    await fs.writeFile(
      path.join(tmpDir, "src", "app.ts"),
      "export function runApp(): string { return 'ok'; }\n"
    );
    await fs.writeFile(
      path.join(tmpDir, "src", "app.spec.ts"),
      "export function testAppSpec(): boolean { return true; }\n"
    );
    await fs.writeFile(
      path.join(tmpDir, "src", "secret.ts"),
      "export function hiddenSecret(): string { return 'shh'; }\n"
    );
    await fs.writeFile(
      path.join(tmpDir, "benchmarks", "fixtures", "auth.ts"),
      "export function fixtureLogin(): boolean { return true; }\n"
    );
    await fs.writeFile(
      path.join(tmpDir, "generated", "nested", "schema.ts"),
      "export interface GeneratedSchema { id: string; }\n"
    );

    const compiler = new ContextCompiler();
    const snap = await compiler.getGraphSnapshot(tmpDir);
    const files = new Set(snap.nodes.map((n) => n.filePath));

    assert.equal(files.has("src/app.ts"), true, "src/app.ts should be indexed");
    assert.equal(files.has("src/app.spec.ts"), false, "*.spec.ts should be ignored");
    assert.equal(files.has("src/secret.ts"), false, "exact path should be ignored");
    assert.equal(
      files.has("benchmarks/fixtures/auth.ts"),
      false,
      "benchmarks/fixtures/ should be ignored"
    );
    assert.equal(
      files.has("generated/nested/schema.ts"),
      false,
      "generated/** should be ignored"
    );

    // Targeting benchmarks/fixtures directly has no .ctxignore in that subfolder -> still indexes!
    const fixtureSnap = await compiler.getGraphSnapshot(
      path.join(tmpDir, "benchmarks", "fixtures")
    );
    assert.equal(
      fixtureSnap.nodes.some((n) => n.name === "fixtureLogin"),
      true,
      "Direct indexing of benchmarks/fixtures should still work"
    );
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test("ContextCompiler applies minRelevanceScore cutoff and maxSymbols cap", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-cutoff-"));
  try {
    await fs.mkdir(path.join(tmpDir, "src"), { recursive: true });

    await fs.writeFile(
      path.join(tmpDir, "src", "auth.ts"),
      [
        "export function authenticateUser(token: string): boolean { return verifyToken(token); }",
        "export function verifyToken(token: string): boolean { return token.length > 0; }",
        "export function issueLoginSession(userId: string): string { return `sess_${userId}`; }",
      ].join("\n")
    );

    // 35 unrelated utility functions in separate files
    for (let i = 0; i < 35; i++) {
      await fs.writeFile(
        path.join(tmpDir, "src", `unrelated_${i}.ts`),
        `export function unrelatedMathHelper_${i}(v: number): number { return v + ${i}; }\n`
      );
    }

    const compiler = new ContextCompiler();
    const res = await compiler.compile(tmpDir, {
      task: "Find how authenticateUser login token verification works",
      tokenBudget: 8000,
    });

    assert.ok(
      res.items.length >= 3 && res.items.length <= 10,
      `expected laser-focused selection (3..10 items), got ${res.items.length}`
    );
    assert.ok(
      res.items.some((i) => i.name === "authenticateUser"),
      "authenticateUser should be selected"
    );

    // Explicit maxSymbols cap
    const capped = await compiler.compile(tmpDir, {
      task: "unrelatedMathHelper",
      tokenBudget: 8000,
      minRelevanceScore: 0,
      maxSymbols: 6,
      maxPerFile: 10,
    });
    assert.equal(capped.items.length, 6, "maxSymbols cap must be strictly respected");
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test("ContextCompiler links JS frontend fetch calls to Python FastAPI routes, caps per-file flooding, and emits Smart Skeletons", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-cross-stack-"));
  try {
    await fs.mkdir(path.join(tmpDir, "backend", "llm_engine"), { recursive: true });
    await fs.mkdir(path.join(tmpDir, "frontend", "src"), { recursive: true });

    await fs.writeFile(
      path.join(tmpDir, "backend", "llm_engine", "query_engine.py"),
      `def run_rag_query(question: str) -> str:\n    return f"Answer for {question}"\n`
    );

    await fs.writeFile(
      path.join(tmpDir, "backend", "api.py"),
      `from llm_engine.query_engine import run_rag_query\n\n@app.post("/api/llm/chat")\nasync def chat_with_llm(payload: dict):\n    return {"answer": run_rag_query(payload["question"])}\n`
    );

    await fs.writeFile(
      path.join(tmpDir, "frontend", "src", "aiChatService.js"),
      `export async function sendChatMessage(question) {\n  const res = await fetch("/api/llm/chat", { method: "POST", body: JSON.stringify({ question }) });\n  return res.json();\n}\n`
    );

    // Build a huge component (> 450 tokens) to test Smart Skeleton emission when budget is tight
    const fillerLines = Array.from(
      { length: 70 },
      (_, idx) => `  const filler_${idx} = "padding_value_${idx}_for_large_component";`
    ).join("\n");
    await fs.writeFile(
      path.join(tmpDir, "frontend", "src", "ChatbotPopup.js"),
      `import { sendChatMessage } from "./aiChatService.js";\n\nexport function ChatbotPopup({ onClose }) {\n  async function handleSend(question) {\n    return await sendChatMessage(question);\n  }\n${fillerLines}\n  return { handleSend, onClose };\n}\n`
    );

    // Noisy utility hub imported/called everywhere + service file with 10 generic CRUD exports
    const crudExports = Array.from(
      { length: 10 },
      (_, idx) => `export async function fetchAdminItem${idx}Api() { return getSurfaceTokens(); }`
    ).join("\n");
    await fs.writeFile(
      path.join(tmpDir, "frontend", "src", "rbacService.js"),
      `export function getSurfaceTokens() { return { bg: "#000" }; }\n${crudExports}\n`
    );

    const compiler = new ContextCompiler();
    const snap = await compiler.getGraphSnapshot(tmpDir);
    assert.ok(
      snap.edges.some((e) => e.kind === "calls_endpoint"),
      "Should link frontend /api/llm/chat fetch to backend @app.post('/api/llm/chat')"
    );

    const res = await compiler.compile(tmpDir, {
      task: "Explain how the backend API and LLM engine connect to the frontend chatbot",
      tokenBudget: 750,
    });

    const files = res.items.map((i) => i.filePath);
    assert.ok(
      files.includes("backend/api.py"),
      `Expected backend/api.py in compiled files, got: ${files.join(", ")}`
    );
    assert.ok(
      files.includes("frontend/src/aiChatService.js"),
      `Expected frontend/src/aiChatService.js in compiled files, got: ${files.join(", ")}`
    );
    assert.ok(
      files.filter((f) => f === "frontend/src/rbacService.js").length <= 4,
      "Per-file diversity cap must prevent rbacService.js from flooding the packet"
    );
    const popupItem = res.items.find((i) => i.name === "ChatbotPopup");
    assert.ok(popupItem, "ChatbotPopup should be selected");
    assert.ok(
      popupItem.tier === 1 && popupItem.isSkeleton === true,
      `Expected ChatbotPopup to pack as Tier 1 Smart Skeleton within tight budget, got tier=${popupItem.tier}, isSkeleton=${popupItem.isSkeleton}`
    );
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test("ContextCompiler resolves mounted FastAPI APIRouter and include_router prefixes to calls_endpoint edges", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-subrouter-"));
  try {
    await fs.mkdir(path.join(tmpDir, "backend", "routes"), { recursive: true });
    await fs.mkdir(path.join(tmpDir, "frontend", "src"), { recursive: true });

    // Case 1: In-file FastAPI APIRouter(prefix="/api/client") + @router.post("/chat")
    await fs.writeFile(
      path.join(tmpDir, "backend", "routes", "client.py"),
      [
        "from fastapi import APIRouter",
        "",
        'router = APIRouter(prefix="/api/client", tags=["client"])',
        "",
        '@router.post("/chat")',
        "async def post_client_chat(payload: dict):",
        '    return {"ok": True, "echo": payload}',
      ].join("\n")
    );

    // Case 2: Cross-file include_router(billing_router, prefix="/api/billing")
    await fs.writeFile(
      path.join(tmpDir, "backend", "routes", "billing.py"),
      [
        "from fastapi import APIRouter",
        "",
        "router = APIRouter()",
        "",
        '@router.get("/invoices")',
        "async def list_billing_invoices():",
        '    return {"invoices": []}',
      ].join("\n")
    );

    await fs.writeFile(
      path.join(tmpDir, "backend", "main.py"),
      [
        "from fastapi import FastAPI",
        "from routes.client import router as client_router",
        "from routes.billing import router as billing_router",
        "",
        "app = FastAPI()",
        "app.include_router(client_router)",
        'app.include_router(billing_router, prefix="/api/billing")',
      ].join("\n")
    );

    await fs.writeFile(
      path.join(tmpDir, "frontend", "src", "apiClient.ts"),
      [
        "export async function sendClientChat(message: string) {",
        '  return fetch("/api/client/chat", { method: "POST", body: JSON.stringify({ message }) });',
        "}",
        "",
        "export async function fetchBillingInvoices() {",
        '  return fetch("/api/billing/invoices");',
        "}",
      ].join("\n")
    );

    const compiler = new ContextCompiler();
    const snap = await compiler.getGraphSnapshot(tmpDir);

    const clientSym = await compiler.expandSymbol(tmpDir, "post_client_chat");
    assert.ok(clientSym, "post_client_chat should be indexed");
    assert.ok(
      clientSym.definedRoutes?.includes("/api/client/chat"),
      `Expected /api/client/chat in definedRoutes, got ${JSON.stringify(clientSym.definedRoutes)}`
    );

    const billingSym = await compiler.expandSymbol(tmpDir, "list_billing_invoices");
    assert.ok(billingSym, "list_billing_invoices should be indexed");
    assert.ok(
      billingSym.definedRoutes?.includes("/api/billing/invoices"),
      `Expected /api/billing/invoices in definedRoutes, got ${JSON.stringify(billingSym.definedRoutes)}`
    );

    const endpointEdges = snap.edges.filter((e) => e.kind === "calls_endpoint");
    assert.ok(
      endpointEdges.some(
        (e) =>
          e.from.includes("sendClientChat") && e.to.includes("post_client_chat")
      ),
      "Expected calls_endpoint edge from sendClientChat -> post_client_chat via APIRouter prefix"
    );
    assert.ok(
      endpointEdges.some(
        (e) =>
          e.from.includes("fetchBillingInvoices") &&
          e.to.includes("list_billing_invoices")
      ),
      "Expected calls_endpoint edge from fetchBillingInvoices -> list_billing_invoices via include_router prefix"
    );
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test("ContextCompiler keeps a function the best match calls, even when its file is at the per-file cap", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-per-file-cap-"));
  try {
    // A shared helper (wait, copy) is called by every db function, so it ranks above
    // the one function the slow route really loops over.
    await fs.writeFile(
      path.join(tmpDir, "db.js"),
      `const DELAY_MS = 5;
const orders = [];
const items = [];
const products = [];
const wait = () => new Promise((resolve) => setTimeout(resolve, DELAY_MS));
const copy = (rows) => rows.map((row) => ({ ...row }));

async function findOrders() {
  await wait();
  return copy(orders);
}

async function findItemsByOrder(orderId) {
  await wait();
  return copy(items.filter((item) => item.orderId === orderId));
}

async function findItemsByOrders(orderIds) {
  await wait();
  const ids = new Set(orderIds);
  return copy(items.filter((item) => ids.has(item.orderId)));
}

async function findProducts() {
  await wait();
  return copy(products);
}

module.exports = { findOrders, findItemsByOrder, findItemsByOrders, findProducts };
`
    );
    await fs.writeFile(
      path.join(tmpDir, "server.js"),
      `const express = require("express");
const db = require("./db");
const app = express();

app.get("/health", (req, res) => {
  res.json({ status: "ok" });
});

app.get("/api/products", async (req, res) => {
  res.json(await db.findProducts());
});

app.get("/api/orders", async (req, res) => {
  const orders = await db.findOrders();
  const result = [];
  for (const order of orders) {
    const items = await db.findItemsByOrder(order.id);
    result.push({ ...order, items });
  }
  res.json(result);
});

app.listen(3000);
`
    );

    const compiler = new ContextCompiler();
    const res = await compiler.compile(tmpDir, {
      task: "Diagnose why the orders page (GET /api/orders) is slow",
      tokenBudget: 4000,
    });
    const names = res.items.map((i) => i.name);
    assert.ok(names.includes("GET /api/orders"), `route missing: ${names.join(", ")}`);
    const looped = res.items.find((i) => i.name === "findItemsByOrder");
    assert.ok(looped, `the function the route loops over must be sent: ${names.join(", ")}`);
    assert.equal(looped.tier, 1, "its body is the evidence, so it is sent in full");
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test("ContextCompiler sends what the best match calls before look-alikes, and does not trust guessed links", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-callees-"));
  try {
    const write = (name: string, code: string) => fs.writeFile(path.join(tmpDir, name), code);
    // 30 functions that look like the task, more than a packet has places for.
    await write(
      "reports.ts",
      Array.from({ length: 30 }, (_, i) => `export function invoiceTotalReport${i}(rows: number[]) {\n  return rows.length + ${i};\n}`).join("\n\n")
    );
    await write("math.ts", `export function addUp(xs: number[]) {\n  return xs.reduce((a, b) => a + b, 0);\n}\n`);
    // Never imported by billing.ts: the call to `.json()` there only shares its name.
    await write("reply.ts", `export function json(x: unknown) {\n  return JSON.stringify(x);\n}\n`);
    await write(
      "billing.ts",
      `import { addUp } from "./math";\n\nexport async function invoiceTotal(res: Response) {\n  const rows = await res.json();\n  return addUp(rows);\n}\n`
    );
    const res = await new ContextCompiler().compile(tmpDir, { task: "invoiceTotal returns a wrong invoice total" });
    const names = res.items.map((i) => i.name);
    assert.deepEqual(names.slice(0, 2), ["invoiceTotal", "addUp"]);
    assert.equal(res.items[1].tier, 1);
    assert.notEqual(res.items.find((i) => i.name === "json")?.tier, 1, "a guessed link is not sent in full");
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test("ContextCompiler puts every function the task names before what the first one calls", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-named-"));
  try {
    const helpers = Array.from({ length: 12 }, (_, i) => `function part${i}(n: number) {\n  return n * ${i} + ${"1 + ".repeat(40)}0;\n}`);
    await fs.writeFile(
      path.join(tmpDir, "stock.ts"),
      `${helpers.join("\n\n")}\n\nexport function countStock(n: number) {\n  return ${helpers.map((_, i) => `part${i}(n)`).join(" + ")};\n}\n`
    );
    await fs.writeFile(path.join(tmpDir, "mail.ts"), `export function sendMail(to: string) {\n  return to.trim();\n}\n`);
    const res = await new ContextCompiler().compile(tmpDir, { task: "Make countStock and sendMail log their input", tokenBudget: 900 });
    const names = res.items.map((i) => i.name);
    assert.deepEqual(names.slice(0, 2).sort(), ["countStock", "sendMail"]);
    assert.ok(names.some((n) => n.startsWith("part")), names.join(", "));
    assert.ok(res.usedTokens <= 900);
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test("ContextCompiler sends every focus symbol, also when they share one file", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-focus-"));
  try {
    const names = ["alpha", "bravo", "carol", "delta", "eagle", "fable", "gamma"];
    await fs.writeFile(
      path.join(tmpDir, "all.ts"),
      names.map((n, i) => `export function ${n}(n: number) {\n  return n + ${i};\n}`).join("\n\n")
    );
    const focusSymbols = names.slice(0, 6);
    const res = await new ContextCompiler().compile(tmpDir, { task: "Explain these", focusSymbols });
    const sent = res.items.map((i) => i.name);
    assert.deepEqual(focusSymbols.filter((n) => !sent.includes(n)), []);
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test("ContextCompiler keeps room for every named function when one of them is very long", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-long-"));
  try {
    const lines = Array.from({ length: 90 }, (_, i) => `  total += rows[${i}] * ${i};`).join("\n");
    await fs.writeFile(
      path.join(tmpDir, "all.ts"),
      `export function sumAllRows(rows: number[]) {\n  let total = 0;\n${lines}\n  return total;\n}\n\n` +
        `export function roundTotal(n: number) {\n  return Math.round(n);\n}\n\nexport function printTotal(n: number) {\n  return String(n);\n}\n`
    );
    const compiler = new ContextCompiler();
    const task = "Make sumAllRows, roundTotal and printTotal accept strings";
    const roomy = await compiler.compile(tmpDir, { task, tokenBudget: 4000 });
    const long = roomy.items.find((i) => i.name === "sumAllRows")!;
    assert.ok(!long.isSkeleton, "sent in full when there is room");
    const tight = await compiler.compile(tmpDir, { task, tokenBudget: long.tokens + 100 });
    assert.deepEqual(tight.items.map((i) => i.name).sort(), ["printTotal", "roundTotal", "sumAllRows"]);
    assert.ok(tight.usedTokens <= long.tokens + 100);
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});
