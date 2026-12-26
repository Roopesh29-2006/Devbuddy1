#!/usr/bin/env node
/**
 * Records one real run of the compiler on this repository for the landing page.
 * Run it again after a change to the compiler: node apps/web/scripts/landing-data.mjs
 */
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { ContextCompiler, countTokens } from "../../../packages/compiler/dist/index.js";

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, "../../../packages");
const TASK = "Fix countTokens so it still works when the tokenizer fails to load";
const BUDGET = 1500;
const LEVELS_OF = "filterLines";

const compiler = new ContextCompiler();
const run = await compiler.compile(root, { task: TASK, tokenBudget: BUDGET });
const graph = compiler.graph;

/** Each line as two characters: how far it is indented, and how long it is. Blank lines are "  ". */
const code = (n) => String.fromCharCode(48 + Math.min(60, n));
const shape = (line) => {
  const text = line.trimEnd();
  if (!text) return "  ";
  const indent = text.length - text.trimStart().length;
  return code(Math.round(indent / 2)) + code(Math.max(1, Math.round((text.length - indent) / 2)));
};

const files = [...graph.files.keys()].sort();
let repoTokens = 0;
const shapes = files.map((file) => {
  const text = fs.readFileSync(path.join(root, file), "utf8").replace(/\r/g, "");
  repoTokens += countTokens(text);
  return { path: file, lines: text.replace(/\n+$/, "").split("\n").map(shape).join("") };
});

const pieces = run.items.map((i) => ({
  name: i.name,
  file: files.indexOf(i.filePath),
  from: i.startLine,
  to: i.endLine,
  full: i.tier === 1 && !i.isSkeleton,
  tokens: i.tokens,
  reason: i.reason,
  code: i.content.replace(/\r/g, ""),
}));

const symbol = [...graph.nodes.values()].find((s) => s.name === LEVELS_OF);
const levels = { name: symbol.name, file: symbol.filePath, full: [symbol.body, symbol.tokensFull], skeleton: [symbol.skeleton, symbol.tokensSkeleton], signature: [symbol.signature, symbol.tokensSig], stub: [symbol.typeStub, symbol.tokensStub] };

const out = {
  task: TASK,
  usedTokens: run.usedTokens,
  wholeFilesTokens: run.rawBaselineTokens,
  repoTokens,
  symbols: run.metrics.totalIndexedSymbols,
  files: shapes,
  pieces,
  levels,
};
if (process.argv.includes("--list")) {
  for (const s of graph.nodes.values()) if (s.tokensSkeleton > 0 && s.tokensFull < 420 && s.tokensFull > 200 && s.tokensSkeleton < s.tokensFull * 0.6) console.log(s.name, s.filePath, s.tokensFull, s.tokensSkeleton, s.tokensSig, s.tokensStub, s.body.split("\n").length);
} else {
  fs.writeFileSync(path.join(here, "../src/landing/run.json"), JSON.stringify(out));
  console.log(files.length, "files", repoTokens, "tokens,", out.usedTokens, "of", out.wholeFilesTokens, "lines", shapes.reduce((n, f) => n + f.lines.length / 2, 0));
}
