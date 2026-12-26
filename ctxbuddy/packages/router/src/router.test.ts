import assert from "node:assert/strict";
import fs from "node:fs/promises";
import http from "node:http";
import type { AddressInfo } from "node:net";
import os from "node:os";
import path from "node:path";
import { after, before, describe, it } from "node:test";
import type { CompileResult, WatcherStatus } from "@ctx-compile/compiler";
import { scoreAndRoute } from "./complexity.js";
import {
  GitHubRepoValidationError,
  parseGitHubRepoUrl,
} from "./githubRepo.js";
import { maskApiKey } from "./provider.js";
import { AdaptiveRouter } from "./proxy.js";
import { createRouterServer, type RouterServerHandle } from "./server.js";
import { scoreShadowParity } from "./shadowCalibration.js";
import { SyntaxGate, verifyResponseSyntax } from "./syntaxGate.js";
import type {
  ApiKeyRecord,
  CalibrationEndpointResponse,
  CalibrationRunResponse,
  ChatCompletionResponse,
  CompareEndpointResponse,
  CompileEndpointResponse,
  ExpandEndpointResponse,
  ProviderTestResult,
  SafeProviderConfig,
  ShadowCalibrationConfig,
  SimulateRouteResponse,
  TelemetryEndpointResponse,
  WorkspaceWithStats,
} from "./types.js";

function makeMockCompileResult(
  overrides: Partial<CompileResult["metrics"]> = {},
  tokens: { used?: number; raw?: number } = {}
): CompileResult {
  const usedTokens = tokens.used ?? 900;
  const rawBaselineTokens = tokens.raw ?? 4500;
  return {
    task: "mock task",
    tokenBudget: 4000,
    usedTokens,
    rawBaselineTokens,
    tokensSaved: rawBaselineTokens - usedTokens,
    savingsPercent: Number(
      (((rawBaselineTokens - usedTokens) / rawBaselineTokens) * 100).toFixed(1)
    ),
    compileTimeMs: 12,
    items: [],
    formattedPacket: "# Compiled Context Packet",
    activeEdges: [],
    otherPlaces: [],
    metrics: {
      complexityScore: 0.25,
      totalIndexedFiles: 10,
      totalIndexedSymbols: 42,
      totalEdges: 28,
      selectedSymbols: 5,
      crossFileHops: 1,
      tier1Count: 2,
      tier2Count: 2,
      tier3Count: 1,
      recommendedModelTier: "fast",
      ...overrides,
    },
  };
}

describe("Complexity-Aware Routing (scoreAndRoute)", () => {
  it("routes low-complexity localized tasks to fast tier with high cost savings", () => {
    const compiled = makeMockCompileResult({
      complexityScore: 0.28,
      crossFileHops: 1,
      tier1Count: 2,
    });

    const decision = scoreAndRoute(
      compiled,
      "Fix typo and add guard check in countTokens helper"
    );

    assert.equal(decision.selectedTier, "fast");
    assert.equal(decision.selectedModel, "gemini-2.5-flash");
    assert.ok(decision.complexityScore < 0.55);
    assert.ok(decision.reasons.length >= 3);
    assert.ok(decision.estimatedCostRawUsd > decision.estimatedCostCompiledUsd);
    assert.ok(decision.estimatedSavingsPercent > 80);
  });

  it("routes high-complexity cross-file architectural refactors to frontier tier", () => {
    const compiled = makeMockCompileResult({
      complexityScore: 0.52,
      crossFileHops: 8,
      tier1Count: 7,
      recommendedModelTier: "frontier",
    });

    const decision = scoreAndRoute(
      compiled,
      "Refactor the cross-file graph architecture and migrate edge weights end-to-end"
    );

    assert.equal(decision.selectedTier, "frontier");
    assert.equal(decision.selectedModel, "gemini-2.5-pro");
    assert.ok(decision.complexityScore >= 0.55);
    assert.ok(
      decision.reasons.some((r) => /cross-file/i.test(r)),
      "expected cross-file reason"
    );
    assert.ok(
      decision.reasons.some((r) => /refactor|architecture/i.test(r)),
      "expected refactor keyword reason"
    );
  });
});

describe("Tree-sitter Syntax Verification Gate", () => {
  const gate = new SyntaxGate();

  it("passes valid TypeScript fenced code blocks", async () => {
    const validResponse = [
      "Here is the updated helper:",
      "",
      "```typescript",
      "export function addTokens(a: number, b: number): number {",
      "  return a + b;",
      "}",
      "```",
    ].join("\n");

    const res = await gate.verify(validResponse, "typescript");
    assert.equal(res.passed, true);
    assert.equal(res.checkedBlocks, 1);
    assert.equal(res.errors.length, 0);
    assert.ok(res.confidence >= 0.9);
  });

  it("catches syntactically invalid TypeScript blocks using web-tree-sitter", async () => {
    const brokenResponse = [
      "Updated code:",
      "",
      "```ts",
      "export function brokenFn(x: number, y: string {",
      "  const z = x + ;",
      "  if (z > 0 {",
      "    return z;",
      "```",
    ].join("\n");

    const res = await gate.verify(brokenResponse, "typescript");
    assert.equal(res.passed, false);
    assert.equal(res.checkedBlocks, 1);
    assert.ok(res.errors.length > 0);
    assert.ok(res.confidence < 0.5);
  });

  it("validates Python blocks and catches invalid Python syntax", async () => {
    const validPy = "```python\ndef greet(name: str) -> str:\n    return f'hi {name}'\n```";
    const invalidPy = "```python\ndef broken(a, b\n    return a +\n```";

    const okRes = await verifyResponseSyntax(validPy, "python");
    assert.equal(okRes.passed, true);
    assert.equal(okRes.checkedBlocks, 1);

    const badRes = await verifyResponseSyntax(invalidPy, "python");
    assert.equal(badRes.passed, false);
    assert.ok(badRes.errors.length > 0);
  });

  it("catches unclosed code fences and empty/refusal outputs", async () => {
    const unclosed = "```typescript\nexport const x = 42;\n";
    const unclosedRes = await gate.verify(unclosed, "typescript");
    assert.equal(unclosedRes.passed, false);
    assert.ok(
      unclosedRes.errors.some((e) => /unclosed/i.test(e)),
      "expected unclosed fence error"
    );

    const emptyRes = await gate.verify("   ");
    assert.equal(emptyRes.passed, false);

    const refusalRes = await gate.verify(
      "I'm sorry, I cannot fulfill this request as an AI language model."
    );
    assert.equal(refusalRes.passed, false);
  });
});

describe("AdaptiveRouter Pipeline & Auto-Escalation", () => {
  let tmpDir: string;
  let telemetryPath: string;
  let fixtureRepo: string;

  before(async () => {
    tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-router-test-"));
    telemetryPath = path.join(tmpDir, "telemetry.json");
    fixtureRepo = path.join(tmpDir, "mini-repo");
    await fs.mkdir(path.join(fixtureRepo, "src"), { recursive: true });

    await fs.writeFile(
      path.join(fixtureRepo, "src", "math.ts"),
      [
        "export interface CalcOptions { precision: number; }",
        "export function sumValues(nums: number[]): number {",
        "  return nums.reduce((acc, n) => acc + n, 0);",
        "}",
        "export function formatTotal(total: number, opts: CalcOptions): string {",
        "  return total.toFixed(opts.precision);",
        "}",
      ].join("\n")
    );

    await fs.writeFile(
      path.join(fixtureRepo, "src", "report.ts"),
      [
        'import { sumValues, formatTotal } from "./math.js";',
        "export function buildReport(values: number[]): string {",
        "  const total = sumValues(values);",
        "  return formatTotal(total, { precision: 2 });",
        "}",
      ].join("\n")
    );
  });

  after(async () => {
    await fs.rm(tmpDir, { recursive: true, force: true });
  });

  it("stays on fast tier when syntax gate passes and auto-escalates to frontier when syntax gate fails", async () => {
    const router = new AdaptiveRouter({
      defaultRepoPath: fixtureRepo,
      telemetryFilePath: telemetryPath,
    });

    // 1. Normal fast-tier run
    const fastRun = await router.simulateOrRoute({
      task: "Fix typo in sumValues helper",
      tokenBudget: 2000,
    });

    assert.equal(fastRun.execution.initialTier, "fast");
    assert.equal(fastRun.execution.finalTier, "fast");
    assert.equal(fastRun.execution.escalated, false);
    assert.equal(fastRun.execution.syntaxGate.passed, true);
    assert.ok(fastRun.execution.syntaxGate.checkedBlocks >= 1);

    // 2. Forced syntax failure -> Tree-sitter catches error -> auto-escalates to frontier
    const escalatedRun = await router.simulateOrRoute({
      task: "Fix typo in sumValues helper",
      tokenBudget: 2000,
      forceSyntaxFailure: true,
    });

    assert.equal(escalatedRun.execution.initialTier, "fast");
    assert.equal(escalatedRun.execution.finalTier, "frontier");
    assert.equal(escalatedRun.execution.escalated, true);
    assert.ok(escalatedRun.execution.escalationReason);
    assert.equal(escalatedRun.execution.syntaxGate.passed, false);
    assert.ok(escalatedRun.execution.syntaxGate.errors.length > 0);
    assert.equal(escalatedRun.execution.finalSyntaxGate?.passed, true);
    assert.ok(escalatedRun.execution.fastOutputPreview);

    // 3. Telemetry persisted to disk and matches runs
    const telemetry = await router.getTelemetry();
    assert.equal(telemetry.summary.totalRequests, 2);
    assert.equal(telemetry.summary.fastRoutedCount, 1);
    assert.equal(telemetry.summary.frontierRoutedCount, 1);
    assert.equal(telemetry.summary.escalationCount, 1);
    assert.equal(telemetry.summary.escalationRatePercent, 50);

    const diskStat = await fs.stat(telemetryPath);
    assert.ok(diskStat.size > 0);
  });
});

describe("HTTP Router Server Endpoints", () => {
  let tmpDir: string;
  let fixtureRepo: string;
  let handle: RouterServerHandle;
  let baseUrl: string;

  before(async () => {
    tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-router-http-"));
    fixtureRepo = path.join(tmpDir, "repo");
    await fs.mkdir(path.join(fixtureRepo, "src"), { recursive: true });
    await fs.writeFile(
      path.join(fixtureRepo, "src", "tokens.ts"),
      [
        "export interface BudgetConfig { maxTokens: number; }",
        "export function checkBudget(used: number, cfg: BudgetConfig): boolean {",
        "  return used <= cfg.maxTokens;",
        "}",
      ].join("\n")
    );

    handle = createRouterServer({
      config: {
        defaultRepoPath: fixtureRepo,
        telemetryFilePath: path.join(tmpDir, "telemetry.json"),
      },
    });
    const info = await handle.start(0, "127.0.0.1");
    baseUrl = info.url;
  });

  after(async () => {
    await handle.stop();
    await fs.rm(tmpDir, { recursive: true, force: true });
  });

  it("handles CORS preflight and GET /health", async () => {
    const optRes = await fetch(`${baseUrl}/api/compile`, {
      method: "OPTIONS",
    });
    assert.equal(optRes.status, 204);
    assert.equal(optRes.headers.get("access-control-allow-origin"), null);

    const healthRes = await fetch(`${baseUrl}/health`);
    assert.equal(healthRes.status, 200);
    const body = (await healthRes.json()) as {
      status: string;
      version: string;
      uptimeMs: number;
      watcher: WatcherStatus;
    };
    assert.equal(body.status, "ok");
    assert.equal(body.version, "0.1.0");
    assert.equal(typeof body.uptimeMs, "number");
    assert.equal(body.watcher.watching, false);
    assert.equal(body.watcher.reindexCount, 0);

    const watchRes = await fetch(`${baseUrl}/api/watch`);
    assert.equal(watchRes.status, 200);
    const watchBody = (await watchRes.json()) as WatcherStatus;
    assert.equal(watchBody.watching, false);
    assert.equal(watchBody.repoPath, path.resolve(fixtureRepo));
  });

  it("enables live RepoWatcher when enableWatcher is true and exposes status on /api/watch and /health", async () => {
    const watchedHandle = createRouterServer({
      enableWatcher: true,
      config: {
        defaultRepoPath: fixtureRepo,
        telemetryFilePath: path.join(tmpDir, "telemetry-watch.json"),
      },
    });
    const info = await watchedHandle.start(0, "127.0.0.1");
    try {
      const watchRes = await fetch(`${info.url}/api/watch`);
      assert.equal(watchRes.status, 200);
      const watchBody = (await watchRes.json()) as WatcherStatus;
      assert.equal(watchBody.watching, true);
      assert.equal(watchBody.repoPath, path.resolve(fixtureRepo));

      const healthRes = await fetch(`${info.url}/health`);
      assert.equal(healthRes.status, 200);
      const healthBody = (await healthRes.json()) as { watcher: WatcherStatus };
      assert.equal(healthBody.watcher.watching, true);
    } finally {
      await watchedHandle.stop();
      assert.equal(watchedHandle.getWatcherStatus().watching, false);
    }
  });

  it("serves POST /api/compile and POST /api/expand", async () => {
    const compileRes = await fetch(`${baseUrl}/api/compile`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        task: "Check budget limit in checkBudget",
        tokenBudget: 2000,
      }),
    });
    assert.equal(compileRes.status, 200);
    const compiled = (await compileRes.json()) as CompileEndpointResponse;
    assert.ok(compiled.compile.items.length > 0);
    assert.ok(compiled.graph.nodes.length > 0);
    assert.ok(
      compiled.routingDecision.selectedTier === "fast" ||
        compiled.routingDecision.selectedTier === "frontier"
    );

    const firstSymbolId = compiled.compile.items[0].symbolId;
    const expandRes = await fetch(`${baseUrl}/api/expand`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ symbolId: firstSymbolId }),
    });
    assert.equal(expandRes.status, 200);
    const expanded = (await expandRes.json()) as ExpandEndpointResponse;
    assert.equal(expanded.symbol.id, firstSymbolId);
    assert.ok(expanded.symbol.body.length > 0);

    const missingRes = await fetch(`${baseUrl}/api/expand`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ symbolId: "nonexistent::symbol:999" }),
    });
    assert.equal(missingRes.status, 404);
  });

  it("serves POST /api/simulate-route, GET /api/telemetry, and POST /v1/chat/completions", async () => {
    const simRes = await fetch(`${baseUrl}/api/simulate-route`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        task: "Explain checkBudget validation",
        tokenBudget: 2000,
        forceSyntaxFailure: true,
      }),
    });
    assert.equal(simRes.status, 200);
    const sim = (await simRes.json()) as SimulateRouteResponse;
    assert.equal(sim.execution.escalated, true);
    assert.equal(sim.execution.finalTier, "frontier");
    assert.equal(sim.execution.syntaxGate.passed, false);

    const chatRes = await fetch(`${baseUrl}/v1/chat/completions`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        model: "auto",
        messages: [{ role: "user", content: "Add guard check in checkBudget" }],
        ctx_compile: {
          tokenBudget: 2000,
          dryRun: true,
        },
      }),
    });
    assert.equal(chatRes.status, 200);
    const chat = (await chatRes.json()) as ChatCompletionResponse;
    assert.equal(chat.object, "chat.completion");
    assert.equal(chat.choices.length, 1);
    assert.ok(chat.choices[0].message.content.length > 0);
    assert.ok(chat.x_ctx_compile.compile.usedTokens > 0);
    assert.equal(chat.x_ctx_compile.execution.escalated, false);

    const telRes = await fetch(`${baseUrl}/api/telemetry`);
    assert.equal(telRes.status, 200);
    const tel = (await telRes.json()) as TelemetryEndpointResponse;
    assert.equal(tel.summary.totalRequests, 2);
    assert.equal(tel.summary.escalationCount, 1);
    assert.equal(tel.recentRuns.length, 2);
  });

  it("manages runtime provider config via GET/POST /api/config and /api/config/test", async () => {
    const initRes = await fetch(`${baseUrl}/api/config`);
    assert.equal(initRes.status, 200);
    const initCfg = (await initRes.json()) as SafeProviderConfig;
    assert.equal(initCfg.provider, "gemini");
    assert.equal(initCfg.hasApiKey, false);
    assert.equal(initCfg.maskedApiKey, null);
    assert.equal(initCfg.liveModeReady, false);
    assert.ok(initCfg.presets.gemini && initCfg.presets.ollama && initCfg.presets.groq);

    // Switch to groq with API key -> preset defaults applied, key masked
    const rawKey = "gsk_super_secret_token_9876";
    const groqRes = await fetch(`${baseUrl}/api/config`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ provider: "groq", apiKey: rawKey }),
    });
    assert.equal(groqRes.status, 200);
    const groqText = await groqRes.text();
    assert.equal(groqText.includes(rawKey), false, "raw API key must never be returned");
    const groqCfg = JSON.parse(groqText) as SafeProviderConfig;
    assert.equal(groqCfg.provider, "groq");
    assert.equal(groqCfg.fastModel, "llama-3.1-8b-instant");
    assert.equal(groqCfg.frontierModel, "llama-3.3-70b-versatile");
    assert.equal(groqCfg.hasApiKey, true);
    assert.equal(groqCfg.maskedApiKey, maskApiKey(rawKey));
    assert.equal(groqCfg.liveModeReady, true);

    // Clear API key -> returns to simulation mode
    const clearRes = await fetch(`${baseUrl}/api/config`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ clearApiKey: true }),
    });
    assert.equal(clearRes.status, 200);
    const clearCfg = (await clearRes.json()) as SafeProviderConfig;
    assert.equal(clearCfg.hasApiKey, false);
    assert.equal(clearCfg.maskedApiKey, null);
    assert.equal(clearCfg.liveModeReady, false);

    // Switch to Ollama -> liveModeReady true without API key
    const ollamaRes = await fetch(`${baseUrl}/api/config`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ provider: "ollama" }),
    });
    assert.equal(ollamaRes.status, 200);
    const ollamaCfg = (await ollamaRes.json()) as SafeProviderConfig;
    assert.equal(ollamaCfg.provider, "ollama");
    assert.equal(ollamaCfg.baseUrl, "http://localhost:11434/v1");
    assert.equal(ollamaCfg.fastModel, "qwen2.5-coder:7b");
    assert.equal(ollamaCfg.frontierModel, "qwen2.5-coder:14b");
    assert.equal(ollamaCfg.liveModeReady, true);

    // Test connectivity against a local mock OpenAI-compatible server (404 /models -> fallback /chat/completions)
    let sawChatFallback = false;
    const mockProvider = http.createServer((req, res) => {
      if (req.url === "/v1/models") {
        res.writeHead(404);
        res.end("not found");
        return;
      }
      if (req.url === "/v1/chat/completions") {
        sawChatFallback = true;
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(
          JSON.stringify({
            choices: [{ message: { content: "pong" } }],
          })
        );
        return;
      }
      res.writeHead(404);
      res.end();
    });
    await new Promise<void>((resolve) =>
      mockProvider.listen(0, "127.0.0.1", () => resolve())
    );
    const mockPort = (mockProvider.address() as AddressInfo).port;

    try {
      await fetch(`${baseUrl}/api/config`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          provider: "custom",
          baseUrl: `http://127.0.0.1:${mockPort}/v1`,
        }),
      });
      const testRes = await fetch(`${baseUrl}/api/config/test`, {
        method: "POST",
      });
      assert.equal(testRes.status, 200);
      const testBody = (await testRes.json()) as ProviderTestResult;
      assert.equal(testBody.ok, true);
      assert.equal(testBody.statusCode, 200);
      assert.equal(sawChatFallback, true);
    } finally {
      await new Promise<void>((resolve) => mockProvider.close(() => resolve()));
      // Reset back to default Gemini simulation mode for subsequent tests
      await fetch(`${baseUrl}/api/config`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ provider: "gemini", clearApiKey: true }),
      });
    }
  });

  it("validates GitHub URLs and rejects invalid/malicious URLs with HTTP 400", async () => {
    const p1 = parseGitHubRepoUrl("https://github.com/expressjs/express");
    assert.deepEqual(p1, {
      owner: "expressjs",
      repo: "express",
      canonicalUrl: "https://github.com/expressjs/express",
    });

    const p2 = parseGitHubRepoUrl("expressjs/express.git");
    assert.equal(p2.canonicalUrl, "https://github.com/expressjs/express");

    const p3 = parseGitHubRepoUrl("https://github.com/my_org/my.repo-1/");
    assert.equal(p3.owner, "my_org");
    assert.equal(p3.repo, "my.repo-1");

    const badInputs = [
      "git@github.com:expressjs/express.git",
      "https://gitlab.com/expressjs/express",
      "http://github.com/expressjs/express",
      "file:///etc/passwd",
      "-evil/repo",
      "owner/--upload-pack=evil",
      "owner/..repo",
      "owner/repo;rm -rf /",
      "https://github.com/owner/repo/tree/main",
      "",
    ];

    for (const bad of badInputs) {
      assert.throws(
        () => parseGitHubRepoUrl(bad),
        GitHubRepoValidationError,
        `expected rejection for: ${bad}`
      );
    }

    const res = await fetch(`${baseUrl}/api/github/load`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ repoUrl: "git@github.com:owner/repo.git" }),
    });
    assert.equal(res.status, 400);
    const errBody = (await res.json()) as { error: string };
    assert.ok(errBody.error.length > 0);
  });

  it("serves POST /api/compare in normal and forceSyntaxFailure modes", async () => {
    // 1. Normal comparison (simulation mode)
    const normalRes = await fetch(`${baseUrl}/api/compare`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        task: "Fix typo in checkBudget helper",
        tokenBudget: 2000,
        dryRun: true,
      }),
    });
    assert.equal(normalRes.status, 200);
    const normal = (await normalRes.json()) as CompareEndpointResponse;
    assert.equal(normal.mode, "simulation");
    assert.equal(normal.baseline.tier, "frontier");
    assert.ok(normal.baseline.filesRead >= 1);
    assert.ok(normal.baseline.inputTokens >= normal.compiled.inputTokens);
    assert.equal(normal.compiled.initialTier, "fast");
    assert.equal(normal.compiled.finalTier, "fast");
    assert.equal(normal.compiled.escalated, false);
    assert.equal(normal.compiled.syntaxGatePassed, true);
    assert.ok(normal.delta.tokensSaved >= 0);
    assert.ok(normal.delta.costSavedUsd >= 0);
    assert.ok(normal.delta.speedupRatio > 0);

    // 2. Forced syntax failure -> Tree-sitter catches error & escalates to frontier
    const escRes = await fetch(`${baseUrl}/api/compare`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        task: "Fix typo in checkBudget helper",
        tokenBudget: 2000,
        forceSyntaxFailure: true,
        dryRun: true,
      }),
    });
    assert.equal(escRes.status, 200);
    const esc = (await escRes.json()) as CompareEndpointResponse;
    assert.equal(esc.compiled.initialTier, "fast");
    assert.equal(esc.compiled.finalTier, "frontier");
    assert.equal(esc.compiled.escalated, true);
    assert.ok(esc.compiled.escalationReason);
    assert.equal(esc.compiled.syntaxGatePassed, true);
  });
});

describe("SaaS SQLite Store, Multi-Workspace Telemetry & Scoped Proxy Keys", () => {
  let tmpDir: string;
  let fixtureRepo: string;
  let handle: RouterServerHandle;
  let baseUrl: string;

  before(async () => {
    tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-router-saas-"));
    fixtureRepo = path.join(tmpDir, "repo");
    await fs.mkdir(path.join(fixtureRepo, "src"), { recursive: true });
    await fs.writeFile(
      path.join(fixtureRepo, "src", "billing.ts"),
      [
        "export interface Invoice { id: string; amountCents: number; }",
        "export function calcTax(inv: Invoice, rate: number): number {",
        "  return Math.round(inv.amountCents * rate);",
        "}",
      ].join("\n")
    );

    handle = createRouterServer({
      config: {
        defaultRepoPath: fixtureRepo,
        dbFilePath: ":memory:",
      },
    });
    const info = await handle.start(0, "127.0.0.1");
    baseUrl = info.url;
  });

  after(async () => {
    await handle.stop();
    await fs.rm(tmpDir, { recursive: true, force: true });
  });

  it("seeds ws_default, creates workspaces, manages scoped keys without leaking secrets, and isolates telemetry", async () => {
    // CORS allows DELETE + SaaS headers
    const optRes = await fetch(`${baseUrl}/api/workspaces`, {
      method: "OPTIONS",
      headers: { Origin: "http://localhost:5173" },
    });
    assert.equal(optRes.status, 204);
    assert.ok(
      optRes.headers.get("access-control-allow-methods")?.includes("DELETE")
    );
    assert.ok(
      optRes.headers
        .get("access-control-allow-headers")
        ?.includes("X-Ctx-Api-Key")
    );

    // Default workspace seeded
    const listRes = await fetch(`${baseUrl}/api/workspaces`);
    assert.equal(listRes.status, 200);
    const listBody = (await listRes.json()) as {
      workspaces: WorkspaceWithStats[];
    };
    assert.ok(listBody.workspaces.some((w) => w.id === "ws_default"));

    // Create a new Team workspace
    const createWsRes = await fetch(`${baseUrl}/api/workspaces`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ name: "Acme Engineering", plan: "team" }),
    });
    assert.equal(createWsRes.status, 201);
    const { workspace } = (await createWsRes.json()) as {
      workspace: WorkspaceWithStats;
    };
    assert.equal(workspace.name, "Acme Engineering");
    assert.equal(workspace.plan, "team");
    assert.equal(workspace.monthlyTokenLimit, 25_000_000);

    // 404 on unknown workspace keys
    const missingWsRes = await fetch(
      `${baseUrl}/api/workspaces/ws_does_not_exist/keys`
    );
    assert.equal(missingWsRes.status, 404);

    // Create a scoped proxy API key (secret returned once)
    const createKeyRes = await fetch(
      `${baseUrl}/api/workspaces/${workspace.id}/keys`,
      {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          name: "CI Proxy Key",
          scopes: ["compile", "route"],
        }),
      }
    );
    assert.equal(createKeyRes.status, 201);
    const { key, secret } = (await createKeyRes.json()) as {
      key: ApiKeyRecord;
      secret: string;
    };
    assert.ok(secret.startsWith("ctx_live_"));
    assert.equal(key.workspaceId, workspace.id);
    assert.equal(key.keyPrefix, secret.slice(0, 13));
    assert.equal(key.lastUsedAt, null);
    assert.equal(key.revokedAt, null);

    // GET /api/workspaces/:id/keys NEVER leaks raw secret or keyHash
    const listKeysRes = await fetch(
      `${baseUrl}/api/workspaces/${workspace.id}/keys`
    );
    assert.equal(listKeysRes.status, 200);
    const listKeysText = await listKeysRes.text();
    assert.equal(listKeysText.includes(secret), false);
    assert.equal(listKeysText.includes("keyHash"), false);
    assert.equal(listKeysText.includes("key_hash"), false);

    // Call /v1/chat/completions with valid ctx_live_ key -> attributes strictly to workspace & updates lastUsedAt
    const chatRes = await fetch(`${baseUrl}/v1/chat/completions`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${secret}`,
      },
      body: JSON.stringify({
        messages: [{ role: "user", content: "Explain calcTax rounding" }],
        ctx_compile: { tokenBudget: 2000, dryRun: true },
      }),
    });
    assert.equal(chatRes.status, 200);
    const chatBody = (await chatRes.json()) as ChatCompletionResponse;
    assert.equal(chatBody.x_ctx_compile.run.workspaceId, workspace.id);
    assert.equal(chatBody.x_ctx_compile.run.apiKeyId, key.id);

    // Verify lastUsedAt updated
    const keysAfterRes = await fetch(
      `${baseUrl}/api/workspaces/${workspace.id}/keys`
    );
    const { keys: keysAfter } = (await keysAfterRes.json()) as {
      keys: ApiKeyRecord[];
    };
    assert.ok(keysAfter[0].lastUsedAt !== null, "lastUsedAt should be updated");

    // Verify workspace telemetry isolation
    const wsTelRes = await fetch(
      `${baseUrl}/api/telemetry?workspaceId=${workspace.id}`
    );
    const wsTel = (await wsTelRes.json()) as TelemetryEndpointResponse;
    assert.equal(wsTel.summary.totalRequests, 1);
    assert.equal(wsTel.recentRuns.length, 1);

    const defTelRes = await fetch(
      `${baseUrl}/api/telemetry?workspaceId=ws_default`
    );
    const defTel = (await defTelRes.json()) as TelemetryEndpointResponse;
    assert.equal(defTel.summary.totalRequests, 0);

    // GET /api/workspaces reflects aggregate stats & activeKeyCount
    const wsAfterRes = await fetch(`${baseUrl}/api/workspaces`);
    const { workspaces: wsAfter } = (await wsAfterRes.json()) as {
      workspaces: WorkspaceWithStats[];
    };
    const acme = wsAfter.find((w) => w.id === workspace.id);
    assert.ok(acme);
    assert.equal(acme.totalRequests, 1);
    assert.ok(acme.totalCompiledTokens > 0);
    assert.equal(acme.activeKeyCount, 1);

    // Revoke key -> subsequent call returns 401
    const delRes = await fetch(
      `${baseUrl}/api/workspaces/${workspace.id}/keys/${key.id}`,
      { method: "DELETE" }
    );
    assert.equal(delRes.status, 200);
    const delBody = (await delRes.json()) as { ok: boolean; keyId: string };
    assert.deepEqual(delBody, { ok: true, keyId: key.id });

    const revokedCall = await fetch(`${baseUrl}/v1/chat/completions`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Ctx-Api-Key": secret,
      },
      body: JSON.stringify({
        messages: [{ role: "user", content: "Should fail" }],
      }),
    });
    assert.equal(revokedCall.status, 401);
  });

  it("enforces requireApiKey: true on /v1/chat/completions", async () => {
    const strictHandle = createRouterServer({
      config: {
        defaultRepoPath: fixtureRepo,
        dbFilePath: ":memory:",
        requireApiKey: true,
      },
    });
    const info = await strictHandle.start(0, "127.0.0.1");
    try {
      // Missing key -> 401
      const noKeyRes = await fetch(`${info.url}/v1/chat/completions`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          messages: [{ role: "user", content: "Explain calcTax" }],
        }),
      });
      assert.equal(noKeyRes.status, 401);

      // Invalid key -> 401
      const badKeyRes = await fetch(`${info.url}/v1/chat/completions`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Authorization: "Bearer ctx_live_totally_bogus_key",
        },
        body: JSON.stringify({
          messages: [{ role: "user", content: "Explain calcTax" }],
        }),
      });
      assert.equal(badKeyRes.status, 401);

      // Provision valid key -> 200
      const keyRes = await fetch(`${info.url}/api/workspaces/ws_default/keys`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ name: "Strict Mode Key" }),
      });
      const { secret } = (await keyRes.json()) as { secret: string };

      const okRes = await fetch(`${info.url}/v1/chat/completions`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Authorization: `Bearer ${secret}`,
        },
        body: JSON.stringify({
          messages: [{ role: "user", content: "Explain calcTax" }],
          ctx_compile: { dryRun: true },
        }),
      });
      assert.equal(okRes.status, 200);
    } finally {
      await strictHandle.stop();
    }
  });
});

describe("Shadow Parity Calibration (Scorer, Passive Sampling & SQLite Endpoints)", () => {
  const gate = new SyntaxGate();
  let tmpDir: string;
  let fixtureRepo: string;
  let handle: RouterServerHandle;
  let baseUrl: string;

  before(async () => {
    tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-router-cal-"));
    fixtureRepo = path.join(tmpDir, "repo");
    await fs.mkdir(path.join(fixtureRepo, "src"), { recursive: true });
    await fs.writeFile(
      path.join(fixtureRepo, "src", "discount.ts"),
      [
        "export interface DiscountRule { code: string; percent: number; }",
        "export function applyDiscount(amountCents: number, rule: DiscountRule): number {",
        "  const cut = Math.round(amountCents * (rule.percent / 100));",
        "  return Math.max(0, amountCents - cut);",
        "}",
      ].join("\n")
    );

    handle = createRouterServer({
      config: {
        defaultRepoPath: fixtureRepo,
        dbFilePath: ":memory:",
      },
    });
    const info = await handle.start(0, "127.0.0.1");
    baseUrl = info.url;
  });

  after(async () => {
    await handle.stop();
    await fs.rm(tmpDir, { recursive: true, force: true });
  });

  it("scores semantically matching Fast vs Frontier outputs high and broken Fast output low", async () => {
    const frontierValid = [
      "Updated implementation:",
      "```typescript",
      "export interface DiscountInput { amountCents: number; percent: number; }",
      "export function applyDiscount(input: DiscountInput): number {",
      "  const bounded = Math.min(100, Math.max(0, input.percent));",
      "  return Math.max(0, input.amountCents - Math.round(input.amountCents * (bounded / 100)));",
      "}",
      "```",
    ].join("\n");

    const fastMatching = [
      "Fast tier implementation:",
      "```typescript",
      "export interface DiscountInput { amountCents: number; percent: number; }",
      "export function applyDiscount(input: DiscountInput): number {",
      "  const bounded = Math.max(0, Math.min(100, input.percent));",
      "  return Math.max(0, input.amountCents - Math.round((input.amountCents * bounded) / 100));",
      "}",
      "```",
    ].join("\n");

    const fastBroken = [
      "Draft:",
      "```typescript",
      "export function applyDiscount(input: { amountCents: number {",
      "  return input.amountCents - ;",
      "```",
    ].join("\n");

    const goodScore = await scoreShadowParity(
      fastMatching,
      frontierValid,
      "typescript",
      gate,
      0.9
    );
    assert.equal(goodScore.astParity, 1);
    assert.ok(goodScore.structuralParity >= 0.85, `got ${goodScore.structuralParity}`);
    assert.ok(goodScore.overallParity >= 0.9, `got ${goodScore.overallParity}`);
    assert.equal(goodScore.passedThreshold, true);

    const badScore = await scoreShadowParity(
      fastBroken,
      frontierValid,
      "typescript",
      gate,
      0.9
    );
    assert.equal(badScore.astParity, 0);
    assert.ok(badScore.overallParity < 0.5, `got ${badScore.overallParity}`);
    assert.equal(badScore.passedThreshold, false);
  });

  it("serves GET /api/calibration, POST /api/calibration/config, POST /api/calibration/run with workspace isolation and passive sampling", async () => {
    // 1. Initial empty state
    const initRes = await fetch(`${baseUrl}/api/calibration`);
    assert.equal(initRes.status, 200);
    const initBody = (await initRes.json()) as CalibrationEndpointResponse;
    assert.equal(initBody.workspaceId, "ws_default");
    assert.equal(initBody.config.shadowSampleRate, 0.1);
    assert.equal(initBody.config.autoPromoteThreshold, 0.9);
    assert.equal(initBody.summary.totalCalibrations, 0);
    assert.equal(initBody.summary.autoPromoteReady, false);
    assert.match(initBody.summary.verifiedBadgeText, /No calibrations yet/i);

    // 2. Update config + validation rejection
    const badCfgRes = await fetch(`${baseUrl}/api/calibration/config`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ autoPromoteThreshold: 0.2 }),
    });
    assert.equal(badCfgRes.status, 400);

    const cfgRes = await fetch(`${baseUrl}/api/calibration/config`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ shadowSampleRate: 0.25, autoPromoteThreshold: 0.9 }),
    });
    assert.equal(cfgRes.status, 200);
    const cfgBody = (await cfgRes.json()) as { config: ShadowCalibrationConfig };
    assert.equal(cfgBody.config.shadowSampleRate, 0.25);
    assert.equal(cfgBody.config.autoPromoteThreshold, 0.9);

    // 3. Explicit calibration run on ws_default
    const runRes = await fetch(`${baseUrl}/api/calibration/run`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        task: "Add guard check in applyDiscount",
        tokenBudget: 2000,
        dryRun: true,
      }),
    });
    assert.equal(runRes.status, 200);
    const runBody = (await runRes.json()) as CalibrationRunResponse;
    assert.equal(runBody.calibration.workspaceId, "ws_default");
    assert.equal(runBody.calibration.astParity, 1);
    assert.ok(runBody.calibration.overallParity >= 0.9);
    assert.equal(runBody.calibration.passedThreshold, true);
    assert.ok(runBody.calibration.costSavingsPercent > 80);
    assert.equal(runBody.summary.totalCalibrations, 1);
    assert.equal(runBody.summary.autoPromoteReady, true);
    assert.match(runBody.summary.verifiedBadgeText, /Parity at .* Lower Cost \(1 sample\)/);

    // 4. Create isolated second workspace and run calibration there
    const wsRes = await fetch(`${baseUrl}/api/workspaces`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ name: "Calibration Team", plan: "team" }),
    });
    const { workspace: teamWs } = (await wsRes.json()) as {
      workspace: WorkspaceWithStats;
    };

    const teamRunRes = await fetch(`${baseUrl}/api/calibration/run`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        task: "Explain applyDiscount bounds",
        tokenBudget: 2000,
        workspaceId: teamWs.id,
        dryRun: true,
      }),
    });
    assert.equal(teamRunRes.status, 200);

    // Confirm workspace isolation
    const defCalRes = await fetch(
      `${baseUrl}/api/calibration?workspaceId=ws_default`
    );
    const defCal = (await defCalRes.json()) as CalibrationEndpointResponse;
    assert.equal(defCal.summary.totalCalibrations, 1);

    const teamCalRes = await fetch(
      `${baseUrl}/api/calibration?workspaceId=${teamWs.id}`
    );
    const teamCal = (await teamCalRes.json()) as CalibrationEndpointResponse;
    assert.equal(teamCal.summary.totalCalibrations, 1);
    assert.equal(teamCal.recentCalibrations[0].workspaceId, teamWs.id);

    // 5. Passive sampling: set shadowSampleRate=1.0 -> simulate-route fast run auto-records calibration
    await fetch(`${baseUrl}/api/calibration/config`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ shadowSampleRate: 1.0 }),
    });

    const simRes = await fetch(`${baseUrl}/api/simulate-route`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        task: "Fix typo in applyDiscount",
        tokenBudget: 2000,
        workspaceId: teamWs.id,
        dryRun: true,
      }),
    });
    assert.equal(simRes.status, 200);
    const simBody = (await simRes.json()) as SimulateRouteResponse;
    assert.equal(simBody.execution.finalTier, "fast");

    const teamCalAfterRes = await fetch(
      `${baseUrl}/api/calibration?workspaceId=${teamWs.id}`
    );
    const teamCalAfter = (await teamCalAfterRes.json()) as CalibrationEndpointResponse;
    assert.equal(teamCalAfter.summary.totalCalibrations, 2);
    assert.equal(
      teamCalAfter.recentCalibrations[0].runId,
      simBody.execution.run.id
    );
  });
});

it("SyntaxGate checks the languages the compiler reads, by their usual fence names", async () => {
  const gate = new SyntaxGate();
  const fence = (lang: string, code: string) => gate.verify(`Here is the change:\n\n\`\`\`${lang}\n${code}\n\`\`\``);
  const good: Array<[string, string]> = [
    ["go", "func Add(a, b int) int {\n\treturn a + b\n}"],
    ["rs", "fn first<'a>(x: &'a str) -> &'a str {\n    x\n}"],
    ["c#", "public class A { public int B() { return 1; } }"],
    ["ruby", "def add(a, b)\n  a + b\nend"],
  ];
  for (const [lang, code] of good) {
    const res = await fence(lang, code);
    assert.ok(res.passed && res.checkedBlocks === 1, `${lang}: ${res.errors.join("; ")}`);
  }
  assert.equal((await fence("go", "func Add(a int int {\n\treturn a\n")).passed, false);
});
