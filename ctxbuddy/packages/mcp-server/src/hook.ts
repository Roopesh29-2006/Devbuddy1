#!/usr/bin/env node
/** Claude Code hook entry point. Any problem here must leave the session untouched. */
import { buildIndex, handleHook, type HookInput } from "./hookLogic.js";

const indexing = process.argv[2] === "--index";
const GIVE_UP_MS = indexing ? 300_000 : 8_000;
setTimeout(() => process.exit(0), GIVE_UP_MS).unref();

try {
  if (indexing) {
    await buildIndex(process.argv[3]);
  } else {
    const chunks: Buffer[] = [];
    for await (const chunk of process.stdin) chunks.push(chunk as Buffer);
    const input = JSON.parse(Buffer.concat(chunks).toString("utf-8")) as HookInput;
    const output = await handleHook(input);
    if (output) process.stdout.write(JSON.stringify(output));
  }
} catch (err) {
  if (process.env.CTX_COMPILE_DEBUG) console.error(err);
}
