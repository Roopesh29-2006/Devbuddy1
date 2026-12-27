/**
 * SafeBuddy's check on the practice pull requests in fixes.mjs.
 * `npm run build` in the main folder first, then `node examples/leaky-shop/pulls.mjs`; `--text` shows the comments.
 */
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { ContextCompiler } from "../../packages/compiler/dist/index.js";
import { checkPull, openPull, pullText } from "../../packages/mcp-server/dist/safebuddy/pullRequest.js";
import { PULLS } from "./fixes.mjs";
import { makeRepo } from "./make-repo.mjs";

const root = fs.mkdtempSync(path.join(os.tmpdir(), "safebuddy-pulls-"));
const started = Date.now();
const first = path.join(root, "app0");
makeRepo(first);
const name = (f) => `${f.check} ${f.page}`;
let wrong = 0;
try {
  // Each in its own copy and on its own port, so that they can run at the same time.
  await Promise.all(
    PULLS.map(async (want, i) => {
      const repoPath = path.join(root, `app${i}`);
      if (i > 0) fs.cpSync(first, repoPath, { recursive: true });
      const pull = openPull(repoPath, "main", want.branch);
      pull.cfg.app.port = 3480 + i;
      const got = await checkPull(pull, { compiler: new ContextCompiler(), say: () => {} });
      const same = (a, b) => JSON.stringify([...a].sort()) === JSON.stringify([...b].sort());
      const ok = got.verdict === want.verdict && same(got.opened.map(name), want.opened) && same(got.closed.map(name), want.closed ?? []) && got.maybeOld.length === 0;
      if (!ok) wrong++;
      console.log(`${ok ? "right" : "WRONG"}  ${want.branch}: ${got.verdict}, opened ${got.opened.length}, closed ${got.closed.length}, open before ${got.stillOpen}, ${Math.round((Date.now() - started) / 1000)} s`);
      if (!ok) for (const k of ["opened", "maybeOld", "closed", "possible", "lost"]) for (const f of got[k]) console.log(`    ${k}: ${name(f)}: ${f.reason}`);
      if (!ok && got.problem) console.log(`    ${got.problem}`);
      if (process.argv.includes("--text")) console.log(pullText(got));
    })
  );
} finally {
  fs.rmSync(root, { recursive: true, force: true, maxRetries: 5, retryDelay: 300 });
}
console.log(`${PULLS.length - wrong} of ${PULLS.length} right, ${Math.round((Date.now() - started) / 1000)} s`);
process.exitCode = wrong > 0 ? 1 : 0;
