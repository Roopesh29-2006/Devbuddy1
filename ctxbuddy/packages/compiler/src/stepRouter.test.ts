import assert from "node:assert/strict";
import test from "node:test";
import { classifyStep, routeStep, SMALL_JOB_TOKENS } from "./stepRouter.js";

test("steps are recognised from the task text", () => {
  assert.equal(classifyStep("explain how checkout works"), "read");
  assert.equal(classifyStep("why is GET /api/orders slow"), "diagnose");
  assert.equal(classifyStep("refactor the order service"), "plan");
  assert.equal(classifyStep("add a delete button to the cart"), "write");
  assert.equal(classifyStep("run the tests"), "check");
});

test("each kind of step starts at its own size and effort", () => {
  const pick = (task: string, complexity?: number) => {
    const r = routeStep({ task, complexity });
    return [r.tier, r.effort, r.agent];
  };
  assert.deepEqual(pick("explain how checkout works", 0.3), ["small", "low", "ctx-scout"]);
  assert.deepEqual(pick("add a delete button", 0.3), ["mid", "medium", "ctx-builder"]);
  assert.deepEqual(pick("add a delete button", 0.7), ["mid", "high", "ctx-builder-high"]);
  assert.deepEqual(pick("refactor the order service", 0.3), ["strong", "high", "ctx-expert"]);
  assert.deepEqual(pick("run the tests"), ["none", null, null]);
});

test("small steps stay in the current chat", () => {
  assert.equal(routeStep({ task: "add a button", complexity: 0.05 }).agent, null);
  assert.equal(routeStep({ task: "fix typo in the title", complexity: 0.8 }).agent, null);
  assert.equal(routeStep({ task: "rename userId everywhere", complexity: 0.8 }).agent, "ctx-builder-high");
  const job = { task: "why is GET /api/orders slow", complexity: 0.4 };
  assert.equal(routeStep({ ...job, codeTokens: 900 }).agent, null);
  assert.equal(routeStep({ ...job, codeTokens: 900, failures: 1 }).agent, "ctx-expert");
  assert.equal(routeStep({ ...job, codeTokens: SMALL_JOB_TOKENS }).agent, "ctx-builder-high");
});

test("a failure raises effort first, then the model, and stops at the top", () => {
  const at = (failures: number) => routeStep({ task: "add a delete button", complexity: 0.3, failures });
  assert.deepEqual([at(1).tier, at(1).effort], ["mid", "high"]);
  assert.deepEqual([at(2).tier, at(2).effort], ["strong", "high"]);
  assert.equal(at(9).agent, "ctx-expert");
  assert.equal(routeStep({ task: "run the tests", failures: 1 }).agent, "ctx-builder-high");
});
