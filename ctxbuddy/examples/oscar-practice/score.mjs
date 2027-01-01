/**
 * `node examples/oscar-practice/score.mjs <django-oscar clone> <its Python>`; add `--details` for every check.
 * Only local copies are attacked. If the version without planted holes shows a proven hole, do not
 * publish it: look at it first, then tell django-oscar's makers in private.
 */
import path from "node:path";
import { score } from "../score.mjs";
import { makeRepo } from "./make-repo.mjs";
import { FIXES, HOLES, KNOWN } from "./patches.mjs";

const [source, python] = process.argv.slice(2);
if (!python) throw new Error("node examples/oscar-practice/score.mjs <django-oscar clone> <its Python>");
await score({ makeRepo: (dir, port) => makeRepo(path.resolve(source), python, dir, port), holes: HOLES, known: KNOWN, fixes: FIXES, workers: 4, port: 8020, cleanRef: "clean" });
