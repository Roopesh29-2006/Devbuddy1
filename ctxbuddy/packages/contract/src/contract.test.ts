import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync, existsSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, resolve } from "node:path";
import { packetsFromRateReport, parseEvidencePacket, seedSymbols, taskFromPacket, worstP95 } from "./index.js";

const here = dirname(fileURLToPath(import.meta.url));
const schemaPath = resolve(here, "../evidence-packet.v1.schema.json");

const proof = {
  schemaVersion: "1",
  kind: "proof",
  runId: "20261218-020000-abcdef",
  createdAt: "2026-12-18T02:00:00Z",
  endpoint: { method: "POST", path: "/checkout" },
  targetP95Ms: 500,
  levels: [
    { users: 10, p95Ms: 120 },
    { users: 100, p95Ms: 1082 },
  ],
  traceSteps: [
    { name: "CartItemRepository.findById", count: 50, totalMs: 600 },
    { name: "CheckoutService.checkout", count: 1 },
  ],
  relatedSymbols: [{ file: "src/main/java/CheckoutService.java", symbol: "CheckoutService.checkout" }],
  suspectedCause: { rule: "repeated-query", text: "N+1 query on cart items" },
  correctness: { same: false, summary: "changed: row count changed: lines [2] -> [4]", rowCountChanged: ["lines [2] -> [4]"] },
  verdict: { result: "BROKE SOMETHING", beforeP95Ms: 1082, afterP95Ms: 142 },
};

test("a proof packet parses", () => {
  const r = parseEvidencePacket(JSON.stringify(proof));
  assert.equal(r.ok, true);
});

test("an unknown verdict is rejected with the path", () => {
  const r = parseEvidencePacket({ ...proof, verdict: { result: "PROBABLY FINE" } });
  assert.equal(r.ok, false);
  if (!r.ok) assert.match(r.error, /verdict\.result/);
});

test("required fields are required", () => {
  const { endpoint: _e, ...noEndpoint } = proof;
  assert.equal(parseEvidencePacket(noEndpoint).ok, false);
  assert.equal(parseEvidencePacket("{not json").ok, false);
});

test("seeds put related symbols first, then the most repeated step", () => {
  const r = parseEvidencePacket(proof);
  assert.ok(r.ok);
  if (!r.ok) return;
  assert.deepEqual(seedSymbols(r.packet).slice(0, 3), [
    "CheckoutService.checkout",
    "CartItemRepository.findById",
    "findById",
  ]);
  assert.match(taskFromPacket(r.packet), /50 x CartItemRepository\.findById/);
});

test("the JSON schema and DevBuddy's pinned copy are identical", () => {
  const schema = readFileSync(schemaPath, "utf8");
  assert.equal(JSON.parse(schema).properties.schemaVersion.const, "1");
  const pinned = resolve(here, "../../../../devbuddy/contract/evidence-packet.v1.schema.json");
  if (!existsSync(pinned)) return; // DevBuddy not checked out next to this repo
  assert.equal(readFileSync(pinned, "utf8").replace(/\r\n/g, "\n"), schema.replace(/\r\n/g, "\n"));
});

test("a rate report becomes one diagnosis packet per page", () => {
  const report = {
    target: { goalP95Ms: 500 },
    verdict: { text: "POST /checkout is slow above 20 requests/s" },
    pagesTested: ["POST /checkout", "GET /products"],
    measured: {
      levels: [
        { offeredPerSecond: 10, pages: [{ page: "POST /checkout", requests: 200, errors: 0, p95Ms: 300 }, { page: "GET /products", requests: 200, errors: 0, p95Ms: 20 }] },
        { offeredPerSecond: 40, pages: [{ page: "POST /checkout", requests: 800, errors: 3, p95Ms: 1082 }] },
      ],
    },
  };
  const ps = packetsFromRateReport(report, { runId: "r1", createdAt: "2026-12-18T02:00:00Z" });
  assert.equal(ps.length, 2);
  assert.equal(ps[0].endpoint.path, "/checkout");
  assert.equal(worstP95(ps[0]), 1082);
  assert.equal(ps[1].levels?.length, 1);
  assert.equal(ps[0].fullSpeed, undefined); // an older report does not say
  const [now] = packetsFromRateReport({ ...report, fullSpeed: "off" }, { runId: "r2", createdAt: "2026-12-18T02:00:00Z" });
  assert.equal(now.fullSpeed, "off");
  assert.match(taskFromPacket(ps[0]), /1082 ms at 40 requests\/s/);
});

test("long row-count lists are shortened, short ones are kept", () => {
  const rows = (after: number[]) => `[].items [${Array(12).fill(3).join(", ")}] -> [${after.join(", ")}]`;
  const r = parseEvidencePacket({
    schemaVersion: "1",
    kind: "proof",
    runId: "r",
    createdAt: "2026-12-21T00:00:00Z",
    endpoint: { method: "GET", path: "/a" },
    correctness: { rowCountChanged: [rows([3, 3, 3, 3, 3, 3, 3, 1, 0, 0, 0, 0]), "[].tags [1, 2] -> [1, 1]"] },
  });
  assert.ok(r.ok);
  assert.deepEqual(r.packet.correctness?.rowCountChanged, [
    "[].items [3 (12 times)] -> [3 (7 times), 1, 0 (4 times)]",
    "[].tags [1, 2] -> [1, 1]",
  ]);
});
