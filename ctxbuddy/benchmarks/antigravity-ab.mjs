#!/usr/bin/env node
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";

const DEFAULT_BRAIN_DIR = path.join(
  os.homedir(),
  ".gemini",
  "antigravity",
  "brain"
);

// Gemini 2.5 Pro reference rates ($ / 1M tokens)
const PRICE_UNCACHED_IN_PER_1M = 2.5;
const PRICE_CACHE_READ_PER_1M = 0.25;
const PRICE_OUTPUT_PER_1M = 10.0;

const CTX_TOOLS = new Set(["compile_context", "expand_symbol", "expand_symbols", "file_outline", "find_references", "inspect_graph"]);

function parseArgs(argv) {
  let brainDir = DEFAULT_BRAIN_DIR;
  let match = "ChatbotPopup";
  let ids = null;
  let turnNumber = 1;
  let writeReport = false;
  let json = false;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--brain" && argv[i + 1]) {
      brainDir = path.resolve(argv[++i]);
    } else if ((arg === "--match" || arg === "-m") && argv[i + 1]) {
      match = argv[++i];
    } else if (arg === "--ids" && argv[i + 1]) {
      ids = new Set(
        argv[++i]
          .split(",")
          .map((s) => s.trim())
          .filter(Boolean)
      );
    } else if (arg === "--turn" && argv[i + 1]) {
      turnNumber = Math.max(1, Number(argv[++i]) || 1);
    } else if (arg === "--write") {
      writeReport = true;
    } else if (arg === "--json") {
      json = true;
    }
  }

  return { brainDir, match, ids, turnNumber, writeReport, json };
}

function extractUserRequest(rawText) {
  if (!rawText) return "";
  const m = /<USER_REQUEST>\s*([\s\S]*?)\s*<\/USER_REQUEST>/i.exec(rawText);
  return (m ? m[1] : rawText).trim();
}

function parseTranscriptTurns(rawJsonl) {
  const turns = [];
  let current = null;

  for (const line of rawJsonl.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed) continue;
    let row;
    try {
      row = JSON.parse(trimmed);
    } catch {
      continue;
    }

    if (row.type === "USER_INPUT") {
      if (current) turns.push(current);
      current = {
        prompt: extractUserRequest(row.content ?? row.text ?? ""),
        startTime: row.created_at ?? null,
        endTime: row.created_at ?? null,
        llmCalls: 0,
        uncachedInputTokens: 0,
        cacheReadTokens: 0,
        outputTokens: 0,
        tools: [],
        readFileCalls: 0,
        shellCalls: 0,
        ctxCompileCalls: 0,
      };
    } else if (row.type === "PLANNER_RESPONSE" && current) {
      current.llmCalls += 1;
      current.uncachedInputTokens += Number(row.input_tokens ?? 0) || 0;
      current.cacheReadTokens += Number(row.cache_read_tokens ?? 0) || 0;
      current.outputTokens += Number(row.output_tokens ?? 0) || 0;
      if (row.created_at) current.endTime = row.created_at;

      for (const tc of row.tool_calls ?? []) {
        const name = String(tc?.name ?? "unknown");
        if (name === "call_mcp_tool") {
          const toolName = String(tc?.args?.ToolName ?? "").replace(/^"|"$/g, "");
          const serverName = String(tc?.args?.ServerName ?? "").replace(/^"|"$/g, "");
          current.tools.push(`mcp:${serverName}/${toolName}`);
          if (serverName === "ctx-compile" || CTX_TOOLS.has(toolName)) {
            current.ctxCompileCalls += 1;
          }
        } else {
          current.tools.push(name);
          if (name === "read_file") current.readFileCalls += 1;
          if (name === "run_command") current.shellCalls += 1;
        }
      }
    }
  }

  if (current) turns.push(current);
  return turns;
}

function computeCostUsd(uncachedIn, cacheRead, out) {
  return (
    (uncachedIn / 1_000_000) * PRICE_UNCACHED_IN_PER_1M +
    (cacheRead / 1_000_000) * PRICE_CACHE_READ_PER_1M +
    (out / 1_000_000) * PRICE_OUTPUT_PER_1M
  );
}

function summarizeRun(cid, turn, mtimeMs) {
  const totalInputTokens = turn.uncachedInputTokens + turn.cacheReadTokens;
  const startMs = turn.startTime ? Date.parse(turn.startTime) : NaN;
  const endMs = turn.endTime ? Date.parse(turn.endTime) : NaN;
  const durationSec =
    Number.isFinite(startMs) && Number.isFinite(endMs) && endMs >= startMs
      ? Number(((endMs - startMs) / 1000).toFixed(1))
      : 0;
  const estimatedCostUsd = Number(
    computeCostUsd(
      turn.uncachedInputTokens,
      turn.cacheReadTokens,
      turn.outputTokens
    ).toFixed(4)
  );

  return {
    conversationId: cid,
    shortId: cid.slice(0, 8),
    mode: turn.ctxCompileCalls > 0 ? "ctx-compile" : "baseline",
    prompt: turn.prompt.slice(0, 80),
    llmCalls: turn.llmCalls,
    toolCalls: turn.tools.length,
    readFileCalls: turn.readFileCalls,
    shellCalls: turn.shellCalls,
    ctxCompileCalls: turn.ctxCompileCalls,
    uncachedInputTokens: turn.uncachedInputTokens,
    cacheReadTokens: turn.cacheReadTokens,
    totalInputTokens,
    outputTokens: turn.outputTokens,
    durationSec,
    estimatedCostUsd,
    timestamp: turn.startTime ?? new Date(mtimeMs).toISOString(),
  };
}

function avg(runs, key) {
  if (runs.length === 0) return 0;
  return runs.reduce((acc, r) => acc + r[key], 0) / runs.length;
}

function pctDiff(before, after) {
  if (before <= 0) return "0.0%";
  return `${(((before - after) / before) * 100).toFixed(1)}%`;
}

function formatTable(headers, rows) {
  const widths = headers.map((h, i) =>
    Math.max(h.length, ...rows.map((r) => String(r[i]).length))
  );
  const sep = `+${widths.map((w) => "-".repeat(w + 2)).join("+")}+`;
  const renderRow = (cols) =>
    `| ${cols.map((c, i) => String(c).padEnd(widths[i])).join(" | ")} |`;
  return [sep, renderRow(headers), sep, ...rows.map(renderRow), sep].join("\n");
}

function buildMarkdownReport(runs, match, turnNumber, delta) {
  const lines = [
    "# Antigravity Real-Time Token A/B Benchmark",
    "",
    `- **Filter:** \`${match}\` (Turn ${turnNumber})`,
    `- **Measured Runs:** ${runs.length} (${runs.filter((r) => r.mode === "baseline").length} baseline, ${runs.filter((r) => r.mode === "ctx-compile").length} ctx-compile)`,
    "",
    "| Run | Mode | LLM Calls | Tools (`read`/`sh`/`mcp`) | Uncached In | Cache Read | Total Prompt Tok | Output Tok | Time | Est. Cost |",
    "| :--- | :--- | ---: | :--- | ---: | ---: | ---: | ---: | ---: | ---: |",
    ...runs.map(
      (r) =>
        `| \`${r.shortId}\` | **${r.mode}** | ${r.llmCalls} | ${r.toolCalls} (${r.readFileCalls}/${r.shellCalls}/${r.ctxCompileCalls}) | ${r.uncachedInputTokens.toLocaleString("en-US")} | ${r.cacheReadTokens.toLocaleString("en-US")} | **${r.totalInputTokens.toLocaleString("en-US")}** | ${r.outputTokens.toLocaleString("en-US")} | ${r.durationSec}s | $${r.estimatedCostUsd.toFixed(4)} |`
    ),
  ];

  if (delta) {
    lines.push(
      "",
      "## Measured Before vs. After Impact",
      "",
      `- **Total Prompt Tokens Saved:** ${delta.totalTokenSavingsPercent} (${Math.round(delta.baselineAvgTotalIn).toLocaleString("en-US")} -> ${Math.round(delta.ctxAvgTotalIn).toLocaleString("en-US")})`,
      `- **Uncached Input Tokens Saved:** ${delta.uncachedSavingsPercent} (${Math.round(delta.baselineAvgUncached).toLocaleString("en-US")} -> ${Math.round(delta.ctxAvgUncached).toLocaleString("en-US")})`,
      `- **LLM Round-Trips Reduced:** ${delta.llmCallsReductionPercent} (${delta.baselineAvgLlmCalls.toFixed(1)} -> ${delta.ctxAvgLlmCalls.toFixed(1)})`,
      `- **Wall-Clock Speedup:** ${delta.speedup} (${delta.baselineAvgDurationSec.toFixed(1)}s -> ${delta.ctxAvgDurationSec.toFixed(1)}s)`,
      `- **API Cost Saved:** ${delta.costSavingsPercent} ($${delta.baselineAvgCost.toFixed(4)} -> $${delta.ctxAvgCost.toFixed(4)})`
    );
  }

  return lines.join("\n") + "\n";
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  let entries = [];
  try {
    entries = await fs.readdir(opts.brainDir, { withFileTypes: true });
  } catch (err) {
    console.error(`Cannot read brain dir ${opts.brainDir}: ${err.message}`);
    process.exit(1);
  }

  const candidates = [];
  for (const entry of entries) {
    if (!entry.isDirectory()) continue;
    const cid = entry.name;
    if (opts.ids && !opts.ids.has(cid) && !opts.ids.has(cid.slice(0, 8))) {
      continue;
    }
    const transcriptPath = path.join(
      opts.brainDir,
      cid,
      ".system_generated",
      "logs",
      "transcript.jsonl"
    );
    try {
      const stat = await fs.stat(transcriptPath);
      const raw = await fs.readFile(transcriptPath, "utf-8");
      const turns = parseTranscriptTurns(raw);
      const targetTurn = turns[opts.turnNumber - 1];
      if (!targetTurn || targetTurn.llmCalls === 0) continue;
      // Ignore meta-coordinator or unrelated turns unless explicitly selected via --ids
      if (
        !opts.ids &&
        (!targetTurn.prompt ||
          !targetTurn.prompt.toLowerCase().includes(opts.match.toLowerCase()))
      ) {
        continue;
      }
      // Exclude prompts that are pasting compiled packets or discussing rules rather than running the task directly
      if (!opts.ids && targetTurn.prompt.includes("Relevant Code Context:")) {
        continue;
      }
      candidates.push({
        mtimeMs: stat.mtimeMs,
        summary: summarizeRun(cid, targetTurn, stat.mtimeMs),
      });
    } catch {
      // Skip conversations without transcript.jsonl
    }
  }

  candidates.sort((a, b) => b.mtimeMs - a.mtimeMs);
  const runs = candidates.map((c) => c.summary);

  const baselineRuns = runs.filter((r) => r.mode === "baseline");
  const ctxRuns = runs.filter((r) => r.mode === "ctx-compile");

  let delta = null;
  if (baselineRuns.length > 0 && ctxRuns.length > 0) {
    const baseIn = avg(baselineRuns, "totalInputTokens");
    const ctxIn = avg(ctxRuns, "totalInputTokens");
    const baseUncached = avg(baselineRuns, "uncachedInputTokens");
    const ctxUncached = avg(ctxRuns, "uncachedInputTokens");
    const baseCalls = avg(baselineRuns, "llmCalls");
    const ctxCalls = avg(ctxRuns, "llmCalls");
    const baseDur = avg(baselineRuns, "durationSec");
    const ctxDur = avg(ctxRuns, "durationSec");
    const baseCost = avg(baselineRuns, "estimatedCostUsd");
    const ctxCost = avg(ctxRuns, "estimatedCostUsd");

    delta = {
      baselineCount: baselineRuns.length,
      ctxCount: ctxRuns.length,
      baselineAvgTotalIn: baseIn,
      ctxAvgTotalIn: ctxIn,
      totalTokenSavingsPercent: pctDiff(baseIn, ctxIn),
      baselineAvgUncached: baseUncached,
      ctxAvgUncached: ctxUncached,
      uncachedSavingsPercent: pctDiff(baseUncached, ctxUncached),
      baselineAvgLlmCalls: baseCalls,
      ctxAvgLlmCalls: ctxCalls,
      llmCallsReductionPercent: pctDiff(baseCalls, ctxCalls),
      baselineAvgDurationSec: baseDur,
      ctxAvgDurationSec: ctxDur,
      speedup: ctxDur > 0 ? `${(baseDur / ctxDur).toFixed(2)}x` : "N/A",
      baselineAvgCost: baseCost,
      ctxAvgCost: ctxCost,
      costSavingsPercent: pctDiff(baseCost, ctxCost),
    };
  }

  if (opts.json) {
    console.log(JSON.stringify({ runs, delta }, null, 2));
    return;
  }

  console.log("");
  console.log("=".repeat(88));
  console.log(
    `  ANTIGRAVITY LIVE TRANSCRIPT BENCHMARK (match: "${opts.match}", turn: ${opts.turnNumber})`
  );
  console.log("=".repeat(88));

  if (runs.length === 0) {
    console.log("No matching Antigravity conversation transcripts found.");
    return;
  }

  const rows = runs.map((r) => [
    r.shortId,
    r.mode,
    r.llmCalls,
    `${r.toolCalls} (${r.readFileCalls}r/${r.shellCalls}s/${r.ctxCompileCalls}m)`,
    r.uncachedInputTokens.toLocaleString("en-US"),
    r.cacheReadTokens.toLocaleString("en-US"),
    r.totalInputTokens.toLocaleString("en-US"),
    r.outputTokens.toLocaleString("en-US"),
    `${r.durationSec}s`,
    `$${r.estimatedCostUsd.toFixed(4)}`,
  ]);

  console.log(
    formatTable(
      [
        "Conv ID",
        "Mode",
        "LLM",
        "Tools (r/s/m)",
        "Uncached",
        "CacheRead",
        "Total In",
        "Out",
        "Time",
        "Est Cost",
      ],
      rows
    )
  );

  if (delta) {
    console.log("\nBefore vs. After Delta (Baseline avg vs. ctx-compile avg):");
    console.log(
      `  - Total Prompt Tokens : ${Math.round(delta.baselineAvgTotalIn).toLocaleString("en-US")} -> ${Math.round(delta.ctxAvgTotalIn).toLocaleString("en-US")} (${delta.totalTokenSavingsPercent} saved)`
    );
    console.log(
      `  - Uncached Input Tok  : ${Math.round(delta.baselineAvgUncached).toLocaleString("en-US")} -> ${Math.round(delta.ctxAvgUncached).toLocaleString("en-US")} (${delta.uncachedSavingsPercent} saved)`
    );
    console.log(
      `  - LLM Round-Trips     : ${delta.baselineAvgLlmCalls.toFixed(1)} -> ${delta.ctxAvgLlmCalls.toFixed(1)} (${delta.llmCallsReductionPercent} fewer)`
    );
    console.log(
      `  - Wall-Clock Latency  : ${delta.baselineAvgDurationSec.toFixed(1)}s -> ${delta.ctxAvgDurationSec.toFixed(1)}s (${delta.speedup} faster)`
    );
    console.log(
      `  - Est. API Cost       : $${delta.baselineAvgCost.toFixed(4)} -> $${delta.ctxAvgCost.toFixed(4)} (${delta.costSavingsPercent} cheaper)`
    );
  } else if (ctxRuns.length === 0) {
    console.log(
      "\nStatus: Waiting for a Turn-1 `ctx-compile` run! Start a fresh chat on the target repo with the same prompt, then re-run `npm run benchmark:agy`."
    );
  }

  if (opts.writeReport) {
    const outPath = path.resolve("benchmarks", "ANTIGRAVITY_AB_REPORT.md");
    await fs.writeFile(
      outPath,
      buildMarkdownReport(runs, opts.match, opts.turnNumber, delta),
      "utf-8"
    );
    console.log(`\nReport written: ${outPath}`);
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
