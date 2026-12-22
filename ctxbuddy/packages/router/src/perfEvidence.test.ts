import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { describe, it } from "node:test";
import { listEvidence } from "./perfEvidence.js";

describe("listEvidence", () => {
  it("returns valid packets newest first, skips invalid ones, and copes with no folder", async () => {
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-ev-"));
    try {
      assert.deepEqual((await listEvidence(dir)).packets, []);
      const ev = path.join(dir, ".perf", "evidence");
      await fs.mkdir(ev, { recursive: true });
      const p = (createdAt: string) => ({ schemaVersion: "1", kind: "diagnosis", runId: "r", createdAt, endpoint: { method: "GET", path: "/cart" } });
      await fs.writeFile(path.join(ev, "1.json"), JSON.stringify(p("2026-12-15T00:00:00Z")));
      await fs.writeFile(path.join(ev, "2.json"), JSON.stringify(p("2026-12-16T00:00:00Z")));
      await fs.writeFile(path.join(ev, "3.json"), "not json");
      const r = await listEvidence(dir);
      assert.deepEqual(r.packets.map((x) => x.createdAt), ["2026-12-16T00:00:00Z", "2026-12-15T00:00:00Z"]);
      assert.equal(r.skipped.length, 1);
    } finally {
      await fs.rm(dir, { recursive: true, force: true });
    }
  });
});
