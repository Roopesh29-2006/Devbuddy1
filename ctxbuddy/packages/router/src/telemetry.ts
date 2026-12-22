import fs from "node:fs/promises";
import path from "node:path";
import type { SaasStore } from "./db.js";
import {
  DEFAULT_WORKSPACE_ID,
  type TelemetryRun,
  type TelemetrySummary,
} from "./types.js";

const MAX_STORED_RUNS = 500;

interface TelemetryFilePayload {
  version: number;
  updatedAt: string;
  runs: TelemetryRun[];
}

export function computeTelemetrySummary(runs: TelemetryRun[]): TelemetrySummary {
  const totalRequests = runs.length;
  if (totalRequests === 0) {
    return {
      totalRequests: 0,
      totalRawTokens: 0,
      totalCompiledTokens: 0,
      totalTokensSaved: 0,
      avgTokenSavingsPercent: 0,
      fastRoutedCount: 0,
      frontierRoutedCount: 0,
      escalationCount: 0,
      escalationRatePercent: 0,
      estimatedRawCostUsd: 0,
      estimatedActualCostUsd: 0,
      estimatedMoneySavedUsd: 0,
      avgCompileTimeMs: 0,
    };
  }

  let totalRawTokens = 0;
  let totalCompiledTokens = 0;
  let totalTokensSaved = 0;
  let fastRoutedCount = 0;
  let frontierRoutedCount = 0;
  let escalationCount = 0;
  let estimatedRawCostUsd = 0;
  let estimatedActualCostUsd = 0;
  let estimatedMoneySavedUsd = 0;
  let totalCompileTimeMs = 0;

  for (const run of runs) {
    totalRawTokens += run.rawTokens;
    totalCompiledTokens += run.compiledTokens;
    totalTokensSaved += run.tokensSaved;
    if (run.finalTier === "fast") {
      fastRoutedCount++;
    } else {
      frontierRoutedCount++;
    }
    if (run.escalated) {
      escalationCount++;
    }
    estimatedRawCostUsd += run.estimatedRawCostUsd;
    estimatedActualCostUsd += run.estimatedActualCostUsd;
    estimatedMoneySavedUsd += run.estimatedMoneySavedUsd;
    totalCompileTimeMs += run.compileTimeMs;
  }

  const avgTokenSavingsPercent =
    totalRawTokens > 0
      ? Number(((totalTokensSaved / totalRawTokens) * 100).toFixed(1))
      : 0;
  const escalationRatePercent = Number(
    ((escalationCount / totalRequests) * 100).toFixed(1)
  );
  const avgCompileTimeMs = Math.round(totalCompileTimeMs / totalRequests);

  return {
    totalRequests,
    totalRawTokens,
    totalCompiledTokens,
    totalTokensSaved,
    avgTokenSavingsPercent,
    fastRoutedCount,
    frontierRoutedCount,
    escalationCount,
    escalationRatePercent,
    estimatedRawCostUsd: Number(estimatedRawCostUsd.toFixed(6)),
    estimatedActualCostUsd: Number(estimatedActualCostUsd.toFixed(6)),
    estimatedMoneySavedUsd: Number(estimatedMoneySavedUsd.toFixed(6)),
    avgCompileTimeMs,
  };
}

export class TelemetryStore {
  private readonly filePath: string | null;
  private readonly saasStore?: SaasStore;
  private runs: TelemetryRun[] = [];
  private loaded = false;
  private writeQueue: Promise<void> = Promise.resolve();

  constructor(filePath?: string | null, saasStore?: SaasStore) {
    this.saasStore = saasStore;
    if (filePath === null) {
      this.filePath = null;
    } else if (filePath !== undefined) {
      this.filePath = path.resolve(filePath);
    } else if (saasStore) {
      this.filePath = null;
    } else {
      this.filePath = path.resolve(
        path.join(process.cwd(), ".ctx-compile", "telemetry.json")
      );
    }
  }

  get path(): string {
    return this.filePath ?? this.saasStore?.filePath ?? ":memory:";
  }

  async load(): Promise<void> {
    if (this.loaded) return;
    if (this.filePath) {
      try {
        const raw = await fs.readFile(this.filePath, "utf-8");
        const parsed = JSON.parse(raw) as
          | Partial<TelemetryFilePayload>
          | TelemetryRun[];
        if (Array.isArray(parsed)) {
          this.runs = parsed;
        } else if (parsed && Array.isArray(parsed.runs)) {
          this.runs = parsed.runs;
        } else {
          this.runs = [];
        }
      } catch {
        this.runs = [];
      }
    }
    this.loaded = true;
  }

  private async persistJson(): Promise<void> {
    if (!this.filePath) return;
    const targetPath = this.filePath;
    const payload: TelemetryFilePayload = {
      version: 1,
      updatedAt: new Date().toISOString(),
      runs: this.runs,
    };
    const serialized = JSON.stringify(payload, null, 2);

    this.writeQueue = this.writeQueue
      .catch(() => undefined)
      .then(async () => {
        await fs.mkdir(path.dirname(targetPath), { recursive: true });
        await fs.writeFile(targetPath, serialized, "utf-8");
      });

    await this.writeQueue;
  }

  async record(
    run: TelemetryRun,
    workspaceId = run.workspaceId ?? DEFAULT_WORKSPACE_ID,
    apiKeyId: string | null = run.apiKeyId ?? null
  ): Promise<TelemetryRun> {
    const enriched: TelemetryRun = {
      ...run,
      workspaceId,
      apiKeyId,
    };

    if (this.saasStore) {
      this.saasStore.recordTelemetryRun(enriched, workspaceId, apiKeyId);
    }

    if (this.filePath || !this.saasStore) {
      await this.load();
      this.runs.push(enriched);
      if (this.runs.length > MAX_STORED_RUNS) {
        this.runs = this.runs.slice(-MAX_STORED_RUNS);
      }
      await this.persistJson();
    }

    return enriched;
  }

  async getRecentRuns(
    limit = 50,
    workspaceId?: string
  ): Promise<TelemetryRun[]> {
    if (this.saasStore) {
      return this.saasStore.getRecentTelemetryRuns(limit, workspaceId);
    }
    await this.load();
    const filtered = workspaceId
      ? this.runs.filter(
          (r) => (r.workspaceId ?? DEFAULT_WORKSPACE_ID) === workspaceId
        )
      : this.runs;
    const safeLimit = Math.max(1, Math.min(500, Math.floor(limit)));
    return filtered.slice(-safeLimit).reverse();
  }

  async getSummary(workspaceId?: string): Promise<TelemetrySummary> {
    if (this.saasStore) {
      return this.saasStore.getTelemetrySummary(workspaceId);
    }
    await this.load();
    const filtered = workspaceId
      ? this.runs.filter(
          (r) => (r.workspaceId ?? DEFAULT_WORKSPACE_ID) === workspaceId
        )
      : this.runs;
    return computeTelemetrySummary(filtered);
  }

  async reset(workspaceId?: string): Promise<void> {
    if (this.saasStore) {
      this.saasStore.resetTelemetry(workspaceId);
    }
    if (this.filePath || !this.saasStore) {
      this.runs = workspaceId
        ? this.runs.filter(
            (r) => (r.workspaceId ?? DEFAULT_WORKSPACE_ID) !== workspaceId
          )
        : [];
      this.loaded = true;
      await this.persistJson();
    }
  }
}
