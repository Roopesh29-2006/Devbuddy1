import assert from "node:assert/strict";
import fs from "node:fs/promises";
import http from "node:http";
import type { AddressInfo } from "node:net";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { AdaptiveRouter } from "./proxy.js";

test("effort follows the step, rises on escalation, and is only sent to models that take it", async () => {
  const seen: Array<Record<string, unknown>> = [];
  let answers: string[] = [];
  const upstream = http.createServer(async (req, res) => {
    let body = "";
    for await (const chunk of req) body += chunk;
    seen.push(JSON.parse(body));
    res.end(JSON.stringify({ choices: [{ message: { content: answers.shift() ?? "" } }] }));
  });
  await new Promise<void>((r) => upstream.listen(0, "127.0.0.1", r));
  const url = `http://127.0.0.1:${(upstream.address() as AddressInfo).port}/v1`;
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-effort-"));
  await fs.writeFile(path.join(dir, "cart.ts"), "export function total(a: number) {\n  return a;\n}\n");

  const route = async (task: string, model: string, replies: string[]) => {
    seen.length = 0;
    answers = replies;
    const router = new AdaptiveRouter({
      upstreamFastUrl: url,
      upstreamFrontierUrl: url,
      fastModel: model,
      frontierModel: `${model}-big`,
      apiKey: "test",
      dbFilePath: path.join(dir, "test.sqlite"),
      shadowSampleRate: 0, // no extra calls in the background
    });
    await router.simulateOrRoute({ repoPath: dir, task, tokenBudget: 1000 });
    router.close(); // an open database cannot be deleted on Windows
    return seen.map((b) => [b.model, b.reasoning_effort]);
  };
  const good = "```ts\nexport const ok = 1;\n```";
  const bad = "```ts\nexport function ( {\n```";
  try {
    assert.deepEqual(await route("explain how total works", "gemini-2.5-flash", [good]), [["gemini-2.5-flash", "low"]]);
    assert.deepEqual(await route("add tax to the total", "gemini-2.5-flash", [good]), [["gemini-2.5-flash", "medium"]]);
    assert.deepEqual(await route("add tax to the total", "gemini-2.5-flash", [bad, good]), [
      ["gemini-2.5-flash", "medium"],
      ["gemini-2.5-flash-big", "high"],
    ]);
    assert.deepEqual(await route("add tax to the total", "gpt-4o-mini", [good]), [["gpt-4o-mini", undefined]]);
  } finally {
    upstream.close();
    await fs.rm(dir, { recursive: true, force: true });
  }
});
