import fs, { type FSWatcher } from "node:fs";
import path from "node:path";
import { ContextCompiler, IGNORE_DIRS } from "./compiler.js";
import {
  CTXIGNORE_FILENAME,
  loadCtxIgnoreSync,
  type CtxIgnoreMatcher,
} from "./ignore.js";
import { detectLanguage } from "./languages.js";

export interface WatcherStatus {
  watching: boolean;
  repoPath: string;
  lastChangedFile: string | null;
  lastIndexedAt: string | null;
  reindexCount: number;
  lastReindexMs: number;
}

export interface RepoWatcherOptions {
  debounceMs?: number;
  onReindex?: (status: WatcherStatus) => void;
  onError?: (error: Error) => void;
}

export class RepoWatcher {
  private readonly compiler: ContextCompiler;
  private readonly absRoot: string;
  private readonly debounceMs: number;
  private readonly onReindex?: (status: WatcherStatus) => void;
  private readonly onError?: (error: Error) => void;

  private fsWatcher: FSWatcher | null = null;
  private debounceTimer: NodeJS.Timeout | null = null;
  private pendingFile: string | null = null;
  private reindexing = false;
  private needsAnotherPass = false;
  private closed = false;
  private ignoreMatcher: CtxIgnoreMatcher;

  private status: WatcherStatus;

  constructor(
    compiler: ContextCompiler,
    repoPath: string,
    options: RepoWatcherOptions = {}
  ) {
    this.compiler = compiler;
    this.absRoot = path.resolve(repoPath);
    this.debounceMs = options.debounceMs ?? 250;
    this.onReindex = options.onReindex;
    this.onError = options.onError;
    this.ignoreMatcher = loadCtxIgnoreSync(this.absRoot);
    this.status = {
      watching: false,
      repoPath: this.absRoot,
      lastChangedFile: null,
      lastIndexedAt: null,
      reindexCount: 0,
      lastReindexMs: 0,
    };
  }

  private shouldIgnore(relPath: string): boolean {
    const normalized = relPath.replace(/\\/g, "/");
    if (normalized === CTXIGNORE_FILENAME) {
      return false;
    }
    const segments = normalized.split("/").filter(Boolean);
    for (const seg of segments) {
      if (IGNORE_DIRS.has(seg)) {
        return true;
      }
    }
    if (this.ignoreMatcher.isIgnored(normalized, false)) {
      return true;
    }
    return detectLanguage(normalized) === null;
  }

  start(): WatcherStatus {
    if (this.fsWatcher && !this.closed) {
      return this.getStatus();
    }

    this.closed = false;
    this.ignoreMatcher = loadCtxIgnoreSync(this.absRoot);
    this.fsWatcher = fs.watch(
      this.absRoot,
      { recursive: true },
      (_eventType, rawFilename) => {
        if (this.closed || !rawFilename) return;
        const relPath = String(rawFilename).replace(/\\/g, "/");
        if (relPath === CTXIGNORE_FILENAME) {
          this.ignoreMatcher = loadCtxIgnoreSync(this.absRoot);
        }
        if (this.shouldIgnore(relPath)) return;

        this.pendingFile = relPath;
        if (this.debounceTimer) {
          clearTimeout(this.debounceTimer);
        }
        this.debounceTimer = setTimeout(() => {
          this.debounceTimer = null;
          void this.triggerReindex();
        }, this.debounceMs);
      }
    );

    this.fsWatcher.on("error", (err) => {
      this.onError?.(err instanceof Error ? err : new Error(String(err)));
    });

    this.status.watching = true;
    return this.getStatus();
  }

  private async triggerReindex(): Promise<void> {
    if (this.closed) return;
    if (this.reindexing) {
      this.needsAnotherPass = true;
      return;
    }

    this.reindexing = true;
    const changedFile = this.pendingFile;
    const start = performance.now();

    try {
      await this.compiler.indexRepo(this.absRoot);
      if (this.closed) return;
      const elapsed = Math.max(1, Math.round(performance.now() - start));
      this.status = {
        watching: !this.closed,
        repoPath: this.absRoot,
        lastChangedFile: changedFile,
        lastIndexedAt: new Date().toISOString(),
        reindexCount: this.status.reindexCount + 1,
        lastReindexMs: elapsed,
      };
      this.onReindex?.(this.getStatus());
    } catch (err) {
      if (!this.closed) {
        this.onError?.(err instanceof Error ? err : new Error(String(err)));
      }
    } finally {
      this.reindexing = false;
      if (this.needsAnotherPass && !this.closed) {
        this.needsAnotherPass = false;
        void this.triggerReindex();
      }
    }
  }

  getStatus(): WatcherStatus {
    return { ...this.status };
  }

  close(): void {
    this.closed = true;
    this.status.watching = false;
    if (this.debounceTimer) {
      clearTimeout(this.debounceTimer);
      this.debounceTimer = null;
    }
    if (this.fsWatcher) {
      this.fsWatcher.close();
      this.fsWatcher = null;
    }
  }
}
