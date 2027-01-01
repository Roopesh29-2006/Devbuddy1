/**
 * `npm run build` in the main folder first, then `node examples/leaky-shop/score.mjs`.
 * In parts, at the same time: `--only good` and `--only wrong`, each with its own SCORE_PORT.
 */
import fs from "node:fs";
import { score } from "../score.mjs";
import { FIXES, HOLES } from "./fixes.mjs";
import { makeRepo } from "./make-repo.mjs";

// The repository has a branch for each fix, so it is made once and then copied.
let first;
const copyRepo = (dir) => (first ? fs.cpSync(first, dir, { recursive: true }) : makeRepo((first = dir)));

await score({ makeRepo: copyRepo, holes: HOLES, fixes: FIXES, workers: 8, port: Number(process.env.SCORE_PORT ?? 3400) });
