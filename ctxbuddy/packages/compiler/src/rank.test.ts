import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { ContextCompiler } from "./compiler.js";
import { queryWords, wordsOf } from "./rank.js";
import type { CompileRequest } from "./types.js";

async function inRepo(files: Record<string, string>, run: (dir: string) => Promise<void>): Promise<void> {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-rank-"));
  try {
    for (const [name, code] of Object.entries(files)) {
      await fs.mkdir(path.dirname(path.join(dir, name)), { recursive: true });
      await fs.writeFile(path.join(dir, name), code);
    }
    await run(dir);
  } finally {
    await fs.rm(dir, { recursive: true, force: true });
  }
}

const compile = (dir: string, request: CompileRequest) => new ContextCompiler().compile(dir, request);

test("words are whole words: plural and tense do not matter, parts of a word do not count", () => {
  assert.deepEqual(wordsOf("findItemsByOrder"), ["find", "item", "by", "order"]);
  assert.deepEqual(wordsOf("caching cached"), ["cach", "cach"]);
  assert.ok(!wordsOf("this history").includes("is"));
  assert.deepEqual(Array.from(queryWords("Fix the orders page (GET /api/orders/:id), it is slow").values()), ["orders", "page", "slow"]);
});

test("code is sent exactly as the file has it, with its export", async () => {
  const file = `/** Adds up. */\nexport function total(rows) {\n  return rows.length;\n}\n\nexport default class Cart {\n  size() {\n    return total([]);\n  }\n}\n\nexport const tax = (n) => {\n  return n * 2;\n};\n`;
  await inRepo({ "cart.js": file }, async (dir) => {
    const { items } = await compile(dir, { task: "total, tax and Cart", focusSymbols: ["total", "tax", "Cart"], tokenBudget: 2000 });
    assert.deepEqual(items.map((i) => i.name).sort(), ["Cart", "tax", "total"]);
    for (const i of items) assert.ok(file.includes(i.content), i.content);
    assert.ok(items.every((i) => /^export /m.test(i.content)));
  });
});

test("a page that only shares GET and /api with the named one is not sent", async () => {
  const page = (name: string, body: string) => `app.get("${name}", async (req, res) => {\n  ${body}\n});\n`;
  await inRepo(
    {
      "server.js": `const db = require("./db");\n${page("/health", 'res.json({ status: "ok" });')}${page("/api/products", "res.json(await db.findProducts());")}${page("/api/orders", "res.json(await db.findOrders());")}`,
      "db.js": `async function findOrders() {\n  return [];\n}\n\nasync function findProducts() {\n  return [];\n}\n\nmodule.exports = { findOrders, findProducts };\n`,
    },
    async (dir) => {
      const { items } = await compile(dir, { task: "Why is the orders page (GET /api/orders) slow, and what is it doing?" });
      const names = items.map((i) => i.name);
      assert.deepEqual(names.slice(0, 2), ["GET /api/orders", "findOrders"]);
      assert.ok(!names.includes("GET /health") && !names.includes("GET /api/products"), names.join(", "));
      assert.equal(items[0].reason, "named in the request");
      assert.equal(items[1].reason, "called by GET /api/orders");
    }
  );
});

test("a long function does not win by its length", async () => {
  const filler = Array.from({ length: 150 }, (_, i) => `  log("step ${i}, refund, order, page, user, ${i}");`).join("\n");
  await inRepo(
    {
      "all.ts": `export function everything() {\n${filler}\n}\n`,
      "refunds.ts": "export function refundPayment(id: string) {\n  return gateway.refund(id);\n}\n",
    },
    async (dir) => {
      const { items } = await compile(dir, { task: "the refund of a payment fails" });
      assert.equal(items[0].name, "refundPayment");
      assert.deepEqual(items[0].matched, ["refund", "payment"]);
    }
  );
});

test("a large class is sent as an outline that says where each method is, and its best method in full", async () => {
  const method = (name: string, line: string) => `  ${name}(input: string): string {\n${Array.from({ length: 12 }, (_, i) => `    const step${i} = "${line} ${i}";`).join("\n")}\n    return input;\n  }\n`;
  const names = ["openFile", "closeFile", "readBlock", "writeBlock", "checkSignature", "listBlocks"];
  await inRepo(
    { "store.ts": `/** Keeps blocks. */\nexport class BlockStore {\n  private readonly limit = 42;\n\n${names.map((n) => method(n, n)).join("\n")}}\n` },
    async (dir) => {
      const { items } = await compile(dir, { task: "the block store accepts a wrong signature", tokenBudget: 1500 });
      const cls = items.find((i) => i.name === "BlockStore")!;
      assert.equal(cls.tier, 2);
      assert.match(cls.content, /private readonly limit = 42;/, "fields are kept");
      for (const n of names) assert.match(cls.content, new RegExp(`${n}\\(input: string\\): string.*// \\d+-\\d+`));
      assert.doesNotMatch(cls.content, /const step3/, "method bodies are not");
      const best = items.find((i) => i.name === "BlockStore.checkSignature")!;
      assert.equal(best.tier, 1);
      const [, from, to] = /checkSignature.*\/\/ (\d+)-(\d+)/.exec(cls.content)!;
      assert.deepEqual([+from, +to], [best.startLine, best.endLine]);
    }
  );
});

test("files whose code does not fit are named, with their likely functions and lines", async () => {
  const files = Object.fromEntries(
    Array.from({ length: 40 }, (_, i) => [
      `src/invoice${i}.ts`,
      `// file ${i}\nexport function invoiceTotal${i}(rows: number[]) {\n${"  rows.push(1, 2, 3, 4, 5, 6, 7, 8, 9);\n".repeat(12)}  return rows.length;\n}\n`,
    ])
  );
  await inRepo(files, async (dir) => {
    const res = await compile(dir, { task: "the invoice total is wrong", tokenBudget: 900 });
    assert.ok(res.usedTokens <= 900);
    assert.ok(res.otherPlaces.length > 0);
    const sent = new Set(res.items.map((i) => i.symbolId));
    for (const p of res.otherPlaces) {
      assert.ok(p.symbols.every((s) => !sent.has(s.symbolId) && s.line === 2));
      assert.ok(res.formattedPacket.includes(`// ${p.filePath}: ${p.symbols[0].name}:2`));
    }
  });
});

test("earlier commits show which files a request is about, when the code itself does not say so", async () => {
  await inRepo(
    {
      "a.ts": "export function run(n: number) {\n  return n + 1;\n}\n",
      "b.ts": "export function start(n: number) {\n  return n + 2;\n}\n",
      "c.ts": "export function begin(n: number) {\n  return n + 3;\n}\n",
    },
    async (dir) => {
      const git = (...args: string[]) => execFileSync("git", ["-C", dir, "-c", "user.name=t", "-c", "user.email=t@example.com", ...args], { stdio: "pipe" });
      git("init", "-q");
      git("add", ".");
      git("commit", "-qm", "First version");
      await fs.appendFile(path.join(dir, "b.ts"), "// later\n");
      git("commit", "-qam", "Rounding of the monthly payslip");
      const res = await compile(dir, { task: "The payslip rounding is off again" });
      const text = JSON.stringify([res.items, res.otherPlaces]);
      assert.ok(text.includes("b.ts"), text);
      assert.ok(!text.includes("a.ts") && !text.includes("c.ts"), text);
    }
  );
});

test("a long description leads to what it repeats, not to a long function that shares its common words", async () => {
  const chat = Array.from({ length: 30 }, (_, i) => `  open("dev buddy chat ${i}, app, start, first, second, answer, text, set");`).join("\n");
  await inRepo(
    {
      "chat.ts": `/** A chat of DevBuddy with the app. */\nexport function openChat() {\n${chat}\n}\n`,
      "ready.ts": "/** When the app counts as up. */\nexport function readyCheck(log: string, text: string) {\n  return log.includes(text);\n}\n",
      ...Object.fromEntries(Array.from({ length: 12 }, (_, i) => [`other${i}.ts`, `/** Starts the app and its chat. */\nexport function part${i}(text: string) {\n  return start(text, "app", "second", "answer");\n}\n`])),
    },
    async (dir) => {
      const task = "When DevBuddy restarts my app during a chat, it sometimes says the app is ready while it is still starting. I have set a text that the app logs when it is ready. A second start counted as ready as soon as the app answered.";
      const { items } = await compile(dir, { task });
      assert.equal(items[0].name, "readyCheck", items.map((i) => i.name).join(", "));
    }
  );
});

test("a feature called load test is product code; test files come first only when a test fails", async () => {
  const main = "app/src/main/java/shop/LoadTest.java";
  const spec = "app/src/test/java/shop/LoadTestTest.java";
  const cls = (name: string) => `package shop;\n\n/** The load test and its verdict. */\npublic class ${name} {\n  /** Verdict of a load test level. */\n  String verdict(int level) {\n    return level > 3 ? "no" : "yes";\n  }\n}\n`;
  await inRepo({ [main]: cls("LoadTest"), [spec]: cls("LoadTestTest") }, async (dir) => {
    const first = async (task: string) => (await compile(dir, { task })).items[0].filePath;
    assert.equal(await first("The verdict of a load test level is wrong. Fix it and add tests."), main);
    assert.equal(await first("The load test fails to give a verdict"), main);
    assert.equal(await first("The verdict test fails"), spec);
  });
});
