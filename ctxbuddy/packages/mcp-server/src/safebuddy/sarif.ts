/** SARIF 2.1.0: the format that GitHub shows under Security, and on the lines of a pull request. No answers are in it. */
import { spawnSync } from "node:child_process";
import type { SecurityFinding, SecurityReport } from "@ctx-compile/contract";
import { CONFIG_NAME } from "./config.js";
import { holeName, topicName } from "./names.js";
import { ruleOf } from "./packet.js";

/** GitHub sorts by this number: from 7 on "high", from 4 on "medium". */
const SCORE = { high: "8.0", medium: "5.5", low: "3.0" } as const;
const LEVEL = { high: "error", medium: "warning", low: "note" } as const;

const severityOf = (f: SecurityFinding) => f.severity ?? "high";
const ruleId = (f: SecurityFinding) => `${f.check}/${f.result === "POSSIBLE" ? "possible" : severityOf(f)}`;

function ruleFor(f: SecurityFinding) {
  const possible = f.result === "POSSIBLE";
  const text = ruleOf(f.check) ?? topicName(f.check);
  return {
    id: ruleId(f),
    name: f.check,
    shortDescription: { text: possible ? `${topicName(f.check)}: a person should look at this` : holeName(f.check) },
    fullDescription: { text },
    help: { text: `${text} In Claude, say: Use SafeBuddy on this project. It fixes the hole on a branch and repeats the attack.` },
    defaultConfiguration: { level: possible ? "note" : LEVEL[severityOf(f)] },
    properties: { tags: ["security", `asvs-${f.asvs}`], ...(possible ? {} : { "security-severity": SCORE[severityOf(f)] }) },
  };
}

/** Proven holes and those that a person should look at. `folder`: where the project stands in its repository. */
export function toSarif(findings: SecurityFinding[], folder = ""): object {
  const shown = findings.filter((f) => f.result === "HOLE PROVEN" || f.result === "POSSIBLE");
  const rules = [...new Map(shown.map((f) => [ruleId(f), ruleFor(f)])).values()];
  return {
    $schema: "https://json.schemastore.org/sarif-2.1.0.json",
    version: "2.1.0",
    runs: [
      {
        tool: { driver: { name: "SafeBuddy", informationUri: "https://github.com/mukeshs464/CTXbuddy", rules } },
        results: shown.map((f) => ({
          ruleId: ruleId(f),
          ruleIndex: rules.findIndex((r) => r.id === ruleId(f)),
          level: ruleFor(f).defaultConfiguration.level,
          message: { text: `${f.page}: ${f.reason}.` },
          // A hole of the whole app has no line of code; the settings of the check are the nearest place.
          locations: [
            {
              physicalLocation: {
                artifactLocation: { uri: `${folder}${f.file ?? CONFIG_NAME}`.split("/").map(encodeURIComponent).join("/") },
                region: { startLine: Math.max(1, f.line ?? 1) },
              },
            },
          ],
          // The same hole keeps its number, wherever its line moves.
          partialFingerprints: { primaryLocationLineHash: f.id },
        })),
      },
    ],
  };
}

export const folderInRepo = (repoPath: string): string => spawnSync("git", ["rev-parse", "--show-prefix"], { cwd: repoPath, encoding: "utf-8", windowsHide: true }).stdout?.trim() ?? "";

export const reportSarif = (repoPath: string, report: SecurityReport): object => toSarif(report.findings, folderInRepo(repoPath));
