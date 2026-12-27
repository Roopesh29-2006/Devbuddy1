/** The whole loop on the practice shop. examples/leaky-shop/score.mjs runs every fix; these are the main cases. */
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";
import { ContextCompiler } from "@ctx-compile/compiler";
import { runCheck } from "./check.js";
import { readSafeConfig } from "./config.js";
import { fixPacket } from "./packet.js";
import { proveFix } from "./prove.js";
import { findPages } from "./surface.js";

const SHOP = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../../../examples/leaky-shop");
const root = fs.mkdtempSync(path.join(os.tmpdir(), "leaky-shop-test-"));
after(() => fs.rmSync(root, { recursive: true, force: true, maxRetries: 5, retryDelay: 300 }));

test("the planted holes are found, a packet names the cause, and fixes get the right verdicts", async () => {
  const load = (file: string) => import(pathToFileURL(path.join(SHOP, file)).href);
  const { HOLES, KEY } = (await load("fixes.mjs")) as { HOLES: string[]; KEY: string };
  const { makeRepo } = (await load("make-repo.mjs")) as { makeRepo(dir: string): void };
  // Two repositories on two ports, so that the proofs can run at the same time.
  const [one, two] = [3461, 3462].map((port) => {
    const repoPath = path.join(root, `shop${port}`);
    makeRepo(repoPath);
    const cfg = readSafeConfig(repoPath);
    cfg.app.port = port;
    cfg.libraries = false; // the tests need no internet; score.mjs checks the old library
    return { repoPath, cfg, compiler: new ContextCompiler(), say: () => {} };
  });

  const found = await runCheck(one);
  const proven = found.findings.filter((f) => f.result === "HOLE PROVEN").map((f) => `${f.check} ${f.page}`);
  assert.deepEqual(proven.sort(), HOLES.filter((h) => !h.startsWith("old-library")).sort());
  assert.doesNotMatch(JSON.stringify(found), /asha-test-pass|sid=/);
  assert.ok(!JSON.stringify(found).includes(KEY), "a found key is never written down");
  assert.ok(found.findings.some((f) => f.check === "key-in-history" && f.result === "POSSIBLE" && f.page.startsWith("deploy.js")));

  const cause = "owner-only:routes/orders.js";
  const packet = await fixPacket({ repoDir: one.repoPath, report: found, cause, pages: (await findPages(one.compiler, one.cfg, one.repoPath, one.repoPath, {})).pages, compiler: one.compiler });
  assert.match(packet, /GET \/api\/orders\/:id \(routes\/orders\.js:\d+\)/);
  assert.match(packet, /do it this project's way\n### GET \/api\/account\/invoices\/:id/);

  const keyPacket = await fixPacket({ repoDir: one.repoPath, report: found, cause: "leaked-key:mail.js", pages: [], compiler: one.compiler });
  assert.match(keyPacket, /const KEY = '<hidden key>'/);
  assert.ok(!keyPacket.includes(KEY.slice(8)));

  const [good, half] = await Promise.all([
    proveFix({ ...one, found, cause, ref: "good/orders" }),
    proveFix({ ...two, found, cause, ref: "wrong/orders-half" }),
  ]);
  assert.equal(good.proof?.verdict, "CLOSED", good.proof?.reasons.join("\n"));
  assert.equal(good.proof?.tests, "pass before, pass after");
  assert.equal(half.proof?.verdict, "STILL OPEN");

  const [headers, hidden] = await Promise.all([
    proveFix({ ...one, found, cause: "security-headers:app", ref: "wrong/headers-block-shop" }),
    proveFix({ ...two, found, cause: "leaked-key:mail.js", ref: "wrong/key-hidden" }),
  ]);
  assert.equal(headers.proof?.verdict, "BROKE SOMETHING");
  assert.match(headers.proof!.reasons.join(), /blocks the script \/public\/shop\.js/);
  assert.equal(hidden.proof?.verdict, "STILL OPEN");

  const [signature, cards] = await Promise.all([
    proveFix({ ...one, found, cause: "webhook-signature:routes/webhooks.js", ref: "wrong/signature-other-name" }),
    proveFix({ ...two, found, cause: "plain-data:cards", ref: "wrong/cards-base64" }),
  ]);
  assert.equal(signature.proof?.verdict, "BROKE SOMETHING");
  assert.match(signature.proof!.reasons.join(), /a rightly signed message to POST \/api\/webhooks\/payment no longer does anything/);
  assert.equal(cards.proof?.verdict, "STILL OPEN");
  assert.doesNotMatch(JSON.stringify([found, cards]), /4242424242424242|5555555555554444|987-65-432/, "private values are never written down");

  for (const { repoPath } of [one, two]) {
    const git = (...args: string[]) => execFileSync("git", args, { cwd: repoPath, encoding: "utf-8" }).trim();
    assert.equal(git("status", "--porcelain"), "", "the user's folder is untouched");
    assert.equal(git("worktree", "list").split("\n").length, 1, "the copies are gone");
  }
});
