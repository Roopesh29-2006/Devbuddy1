import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { describe, it } from "node:test";
import type { CompileResult } from "@ctx-compile/compiler";
import { AGENT_RULE_CONTENT, installAgentRule, resolveMcpServerDistPath, runInit } from "./init.js";
import { capFormattedPacket } from "./packetCap.js";

async function withTempDir(fn: (dir: string) => Promise<void>): Promise<void> {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-compile-init-test-"));
  try {
    await fn(dir);
  } finally {
    await fs.rm(dir, { recursive: true, force: true });
  }
}

describe("ctx-compile init MCP auto-installer", () => {
  it("creates a fresh config file and missing parent directories", async () => {
    await withTempDir(async (tmpDir) => {
      const configPath = path.join(tmpDir, "nested", "antigravity", "mcp_config.json");
      const summary = await runInit({
        target: "antigravity",
        configPath,
      });

      assert.equal(summary.dryRun, false);
      assert.equal(summary.results.length, 1);
      assert.equal(summary.results[0].action, "created");
      assert.equal(summary.results[0].existed, false);
      assert.equal(summary.results[0].backupPath, null);
      assert.ok(
        summary.mcpServerDistPath.endsWith("packages/mcp-server/dist/index.js"),
        `Expected forward-slash dist/index.js path, got: ${summary.mcpServerDistPath}`
      );
      assert.ok(!summary.mcpServerDistPath.includes("\\"));

      const written = JSON.parse(await fs.readFile(configPath, "utf-8"));
      assert.deepEqual(written, {
        mcpServers: {
          "ctx-compile": {
            command: "node",
            args: [resolveMcpServerDistPath()],
          },
        },
      });

      // No backup file should exist for a newly created config
      await assert.rejects(() => fs.stat(`${configPath}.bak`), {
        code: "ENOENT",
      });
    });
  });

  it("non-destructively merges into an existing config and writes a .bak backup", async () => {
    await withTempDir(async (tmpDir) => {
      const configPath = path.join(tmpDir, "mcp.json");
      const original = {
        theme: "dark",
        mcpServers: {
          filesystem: {
            command: "npx",
            args: ["-y", "@modelcontextprotocol/server-filesystem", "/tmp"],
          },
        },
      };
      const originalText = JSON.stringify(original, null, 2);
      await fs.writeFile(configPath, originalText, "utf-8");

      const summary = await runInit({
        target: "cursor",
        configPath,
      });

      assert.equal(summary.results[0].action, "updated");
      assert.equal(summary.results[0].existed, true);
      assert.equal(summary.results[0].backupPath, `${configPath}.bak`);

      // Backup preserves exact original content
      const backupText = await fs.readFile(`${configPath}.bak`, "utf-8");
      assert.equal(backupText, originalText);

      // Merged file preserves existing top-level keys and sibling mcpServers
      const merged = JSON.parse(await fs.readFile(configPath, "utf-8"));
      assert.equal(merged.theme, "dark");
      assert.deepEqual(merged.mcpServers.filesystem, original.mcpServers.filesystem);
      assert.deepEqual(merged.mcpServers["ctx-compile"], {
        command: "node",
        args: [resolveMcpServerDistPath()],
      });
    });
  });

  it("previews changes in --dry-run mode without writing configs or backups", async () => {
    await withTempDir(async (tmpDir) => {
      const freshPath = path.join(tmpDir, "fresh", "mcp_config.json");
      const dryFresh = await runInit({
        target: "antigravity",
        configPath: freshPath,
        dryRun: true,
      });
      assert.equal(dryFresh.dryRun, true);
      assert.equal(dryFresh.results[0].action, "would_create");
      assert.equal(dryFresh.results[0].backupPath, null);
      await assert.rejects(() => fs.stat(freshPath), { code: "ENOENT" });

      const existingPath = path.join(tmpDir, "existing.json");
      const originalText = JSON.stringify({ mcpServers: { keep: { command: "echo", args: [] } } });
      await fs.writeFile(existingPath, originalText, "utf-8");

      const dryUpdate = await runInit({
        target: "claude",
        configPath: existingPath,
        dryRun: true,
      });
      assert.equal(dryUpdate.results[0].action, "would_update");
      assert.equal(dryUpdate.results[0].backupPath, null);
      assert.equal(await fs.readFile(existingPath, "utf-8"), originalText);
      await assert.rejects(() => fs.stat(`${existingPath}.bak`), {
        code: "ENOENT",
      });
    });
  });

  it("rejects malformed JSON without clobbering the file", async () => {
    await withTempDir(async (tmpDir) => {
      const brokenPath = path.join(tmpDir, "broken.json");
      const brokenContent = '{ "mcpServers": { "oops": ';
      await fs.writeFile(brokenPath, brokenContent, "utf-8");

      await assert.rejects(
        () => runInit({ target: "antigravity", configPath: brokenPath }),
        /malformed JSON/i
      );

      // Original file remains untouched and no .bak was written
      assert.equal(await fs.readFile(brokenPath, "utf-8"), brokenContent);
      await assert.rejects(() => fs.stat(`${brokenPath}.bak`), {
        code: "ENOENT",
      });
    });
  });

  it("resolves all 3 default client targets safely inside an isolated homeDir", async () => {
    await withTempDir(async (fakeHome) => {
      const summary = await runInit({
        target: "all",
        homeDir: fakeHome,
      });

      assert.equal(summary.results.length, 3);
      const targets = summary.results.map((r) => r.target);
      assert.deepEqual(targets, ["antigravity", "cursor", "claude"]);

      for (const res of summary.results) {
        assert.equal(res.action, "created");
        assert.ok(res.configPath.startsWith(fakeHome));
        if (res.target === "antigravity") {
          assert.ok(
            res.configPath.endsWith(path.join(".gemini", "config", "mcp_config.json")),
            `Expected .gemini/config/mcp_config.json, got ${res.configPath}`
          );
        }
        const parsed = JSON.parse(await fs.readFile(res.configPath, "utf-8"));
        assert.deepEqual(parsed.mcpServers["ctx-compile"], {
          command: "node",
          args: [resolveMcpServerDistPath()],
        });
      }
    });
  });

  it("installs .agents/rules/ctx-compile.md (always_on) and non-destructively updates GEMINI.md", async () => {
    await withTempDir(async (repoDir) => {
      const existingGeminiPath = path.join(repoDir, "GEMINI.md");
      await fs.writeFile(existingGeminiPath, "# Existing Project Rules\nKeep tests green.\n", "utf-8");

      const dryRes = await installAgentRule(repoDir, true);
      assert.equal(dryRes.action, "would_create");
      assert.ok(dryRes.rulePath.endsWith(path.join(".agents", "rules", "ctx-compile.md")));
      assert.ok(dryRes.geminiMdPath.endsWith("GEMINI.md"));
      await assert.rejects(() => fs.stat(dryRes.rulePath), { code: "ENOENT" });

      const created = await installAgentRule(repoDir, false);
      assert.equal(created.action, "created");
      const content = await fs.readFile(created.rulePath, "utf-8");
      assert.equal(content, AGENT_RULE_CONTENT);
      assert.ok(content.includes("trigger: always_on"));
      assert.ok(content.includes("compile_context"));
      assert.ok(content.includes("tokenBudget: 2200"));
      assert.ok(content.includes("expand_symbols"));

      const geminiContent = await fs.readFile(created.geminiMdPath, "utf-8");
      assert.ok(geminiContent.includes("# Existing Project Rules"));
      assert.ok(geminiContent.includes("Keep tests green."));
      assert.ok(geminiContent.includes("<!-- ctx-compile:start -->"));
      assert.ok(geminiContent.includes("compile_context"));
      assert.ok(geminiContent.includes("expand_symbols"));
    });
  });

  it("caps oversized formatted packets cleanly at symbol boundaries with omitted symbolIds footer", () => {
    const makeItem = (idx: number) => ({
      symbolId: `src/mod_${idx}.ts::fn_${idx}:1`,
      name: `fn_${idx}`,
      kind: "function" as const,
      filePath: `src/mod_${idx}.ts`,
      startLine: 1,
      endLine: 20,
      tier: 1 as const,
      score: Number((1 - idx * 0.1).toFixed(2)),
      tokens: 250,
      reason: "direct-seed-match",
      content: `export function fn_${idx}() {\n  return "${"x".repeat(600)}";\n}`,
    });

    const items = [makeItem(0), makeItem(1), makeItem(2), makeItem(3)];
    const header = "# Compiled Context Packet\n- Task: test cap\n- Budget: 1000 / 2200 tokens";
    const fullPacket = [
      header,
      ...items.map(
        (i) =>
          `// [LEVEL 1 - Full Body] ${i.filePath}:${i.startLine}-${i.endLine} | ${i.name} (score: ${i.score}, ${i.reason}, ${i.tokens} tok)\n${i.content}`
      ),
    ].join("\n\n");

    const fakeResult = {
      task: "test cap",
      tokenBudget: 2200,
      usedTokens: 1000,
      rawBaselineTokens: 4000,
      tokensSaved: 3000,
      savingsPercent: 75,
      compileTimeMs: 5,
      items,
      formattedPacket: fullPacket,
      metrics: {
        complexityScore: 0.3,
        totalIndexedFiles: 4,
        totalIndexedSymbols: 4,
        totalEdges: 2,
        selectedSymbols: 4,
        crossFileHops: 1,
        tier1Count: 4,
        tier2Count: 0,
        tier3Count: 0,
        recommendedModelTier: "fast" as const,
      },
      activeEdges: [],
      otherPlaces: [],
    } satisfies CompileResult;

    const capped = capFormattedPacket(fakeResult, 1800);
    assert.ok(capped.length <= 1800, `Expected <= 1800 chars, got ${capped.length}`);
    assert.ok(capped.includes("fn_0"), "Top symbol must be preserved");
    assert.ok(capped.includes("expand_symbols"), "Footer must instruct batch expand_symbols");
    assert.ok(
      capped.includes("src/mod_3.ts::fn_3:1"),
      "Omitted symbolId must be listed in footer"
    );

    // One long piece in the middle must not keep the short ones after it out.
    const long = { ...items[1], content: `export function fn_1() {\n  return "${"y".repeat(5000)}";\n}` };
    const short = { ...items[2], content: "export function fn_2() {}" };
    const mixed = capFormattedPacket({ ...fakeResult, items: [items[0], long, short] }, 1500);
    assert.ok(mixed.length <= 1500);
    assert.ok(mixed.includes("export function fn_2() {}"), "the short piece still fits");
    assert.ok(!mixed.includes("yyyy"));
    assert.match(mixed, /kept 2\/3 symbols[\s\S]*src\/mod_1\.ts::fn_1:1$/);
  });
});
