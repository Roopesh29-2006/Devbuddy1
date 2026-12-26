/** Background process: counts the tokens of one shortened output for the report. */
import fs from "node:fs/promises";
import { countTokens } from "@ctx-compile/compiler/tokens";
import { recordSaving, type UncountedSaving } from "./store.js";

const job = process.argv[2];
const saving = JSON.parse(await fs.readFile(job, "utf-8")) as UncountedSaving;
await recordSaving({ ...saving, before: countTokens(saving.before), after: countTokens(saving.after) });
await fs.rm(job, { force: true }); // last: until then the store is still in use
