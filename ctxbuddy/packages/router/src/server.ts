import http, { type IncomingMessage, type ServerResponse } from "node:http";
import type { AddressInfo } from "node:net";
import { GRAMMAR_FILES, RepoWatcher, type SupportedLanguage, type WatcherStatus } from "@ctx-compile/compiler";
import { z } from "zod";
import { ADMIN_TOKEN_HEADER, callerOf, localControlAllowed, originAllowed, readAccessRules, sharedRepo } from "./access.js";
import { GitHubRepoValidationError } from "./githubRepo.js";
import { AdaptiveRouter } from "./proxy.js";
import { readAudit } from "@ctx-compile/mcp-server/audit";
import { readRecent, readReport } from "@ctx-compile/mcp-server/report";
import { readSecurity } from "@ctx-compile/mcp-server/security";
import { listEvidence } from "./perfEvidence.js";
import { serveWeb } from "./webFiles.js";
import { DevBuddyBridge } from "./devbuddyBridge.js";
import { DEFAULT_WORKSPACE_ID, type RouterConfig } from "./types.js";

const SERVER_VERSION = "0.1.0";
const MAX_BODY_BYTES = 2 * 1024 * 1024; // 2 MB

const SupportedLanguageSchema = z.enum(
  Object.keys(GRAMMAR_FILES) as [SupportedLanguage, ...SupportedLanguage[]]
);

const ProviderIdSchema = z.enum([
  "gemini",
  "openai",
  "groq",
  "ollama",
  "custom",
]);

const WorkspacePlanSchema = z.enum(["free", "pro", "team"]);

const CreateWorkspaceBodySchema = z.object({
  name: z.string().trim().min(1, "name is required").max(80),
  plan: WorkspacePlanSchema.optional(),
});

const CreateKeyBodySchema = z.object({
  name: z.string().trim().min(1, "name is required").max(80),
  scopes: z.array(z.string().min(1)).optional(),
});

const CompileBodySchema = z.object({
  repoPath: z.string().optional(),
  task: z.string().min(1, "task is required"),
  tokenBudget: z.number().int().positive().max(100_000).optional(),
  focusFiles: z.array(z.string()).optional(),
  focusSymbols: z.array(z.string()).optional(),
  workspaceId: z.string().optional(),
});

const ExpandBodySchema = z.object({
  repoPath: z.string().optional(),
  symbolId: z.string().min(1, "symbolId is required"),
});

const SimulateRouteBodySchema = z.object({
  repoPath: z.string().optional(),
  task: z.string().min(1, "task is required"),
  tokenBudget: z.number().int().positive().max(100_000).optional(),
  focusFiles: z.array(z.string()).optional(),
  focusSymbols: z.array(z.string()).optional(),
  forceSyntaxFailure: z.boolean().optional(),
  dryRun: z.boolean().optional(),
  language: SupportedLanguageSchema.optional(),
  workspaceId: z.string().optional(),
});

const CompareBodySchema = z.object({
  repoPath: z.string().optional(),
  task: z.string().min(1, "task is required"),
  tokenBudget: z.number().int().positive().max(100_000).optional(),
  focusFiles: z.array(z.string()).optional(),
  focusSymbols: z.array(z.string()).optional(),
  forceSyntaxFailure: z.boolean().optional(),
  dryRun: z.boolean().optional(),
  workspaceId: z.string().optional(),
});

const ConfigUpdateBodySchema = z.object({
  provider: ProviderIdSchema.optional(),
  baseUrl: z.string().url("baseUrl must be a valid URL").optional(),
  apiKey: z.string().optional(),
  clearApiKey: z.boolean().optional(),
  fastModel: z.string().min(1).optional(),
  frontierModel: z.string().min(1).optional(),
});

const GitHubLoadBodySchema = z.object({
  repoUrl: z.string().min(1, "repoUrl is required"),
  refresh: z.boolean().optional(),
});

const CalibrationConfigBodySchema = z.object({
  shadowSampleRate: z.number().min(0).max(1).optional(),
  autoPromoteThreshold: z.number().min(0.5).max(0.99).optional(),
});

const CalibrationRunBodySchema = z.object({
  repoPath: z.string().optional(),
  task: z.string().min(1, "task is required"),
  tokenBudget: z.number().int().positive().max(100_000).optional(),
  focusFiles: z.array(z.string()).optional(),
  focusSymbols: z.array(z.string()).optional(),
  language: SupportedLanguageSchema.optional(),
  workspaceId: z.string().optional(),
  dryRun: z.boolean().optional(),
  forceSyntaxFailure: z.boolean().optional(),
});

const ChatMessageSchema = z.object({
  role: z.enum(["system", "user", "assistant", "tool"]),
  content: z.string(),
});

const ChatCompletionsBodySchema = z.object({
  model: z.string().optional(),
  messages: z
    .array(ChatMessageSchema)
    .min(1, "messages must contain at least one message"),
  temperature: z.number().min(0).max(2).optional(),
  max_tokens: z.number().int().positive().max(32_000).optional(),
  workspaceId: z.string().optional(),
  ctx_compile: z
    .object({
      repoPath: z.string().optional(),
      task: z.string().optional(),
      tokenBudget: z.number().int().positive().max(100_000).optional(),
      focusFiles: z.array(z.string()).optional(),
      focusSymbols: z.array(z.string()).optional(),
      language: SupportedLanguageSchema.optional(),
      dryRun: z.boolean().optional(),
      forceSyntaxFailure: z.boolean().optional(),
      workspaceId: z.string().optional(),
    })
    .optional(),
});

export interface RouterServerOptions {
  router?: AdaptiveRouter;
  config?: RouterConfig;
  port?: number;
  host?: string;
  enableWatcher?: boolean;
  devbuddy?: DevBuddyBridge;
  /** Folder of the built dashboard, to serve it from this server too. */
  webDir?: string;
  /** Token other computers must send to use /api. Default: CTX_ADMIN_TOKEN. */
  adminToken?: string;
  /** Websites that may call this server from a browser. Default: CTX_ALLOWED_ORIGINS, separated by commas. */
  allowedOrigins?: string[];
}

export interface RouterServerHandle {
  server: http.Server;
  router: AdaptiveRouter;
  getWatcherStatus: () => WatcherStatus;
  start: (
    port?: number,
    host?: string
  ) => Promise<{ port: number; host: string; url: string }>;
  stop: () => Promise<void>;
}

interface RequestAuthContext {
  authenticated: boolean;
  workspaceId?: string;
  apiKeyId: string | null;
}

/** Lets a browser hand our answer to the calling page, only when that page may use this server. */
function setCorsHeaders(res: ServerResponse, allowedOrigin: string | undefined): void {
  res.setHeader("Vary", "Origin");
  if (!allowedOrigin) return;
  res.setHeader("Access-Control-Allow-Origin", allowedOrigin);
  res.setHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
  res.setHeader(
    "Access-Control-Allow-Headers",
    "Content-Type, Authorization, X-Requested-With, X-Ctx-Api-Key, X-Ctx-Workspace-Id, X-Ctx-Admin-Token"
  );
  res.setHeader("Access-Control-Max-Age", "600");
}

function sendJson(
  res: ServerResponse,
  statusCode: number,
  payload: unknown
): void {
  const body = JSON.stringify(payload);
  res.writeHead(statusCode, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(body),
  });
  res.end(body);
}

async function readJsonBody(req: IncomingMessage): Promise<unknown> {
  const chunks: Buffer[] = [];
  let totalBytes = 0;

  for await (const chunk of req) {
    const buf = typeof chunk === "string" ? Buffer.from(chunk) : chunk;
    totalBytes += buf.length;
    if (totalBytes > MAX_BODY_BYTES) {
      throw new HttpError(413, "Request body exceeds 2MB limit");
    }
    chunks.push(buf);
  }

  const raw = Buffer.concat(chunks).toString("utf-8").trim();
  if (!raw) {
    return {};
  }

  try {
    return JSON.parse(raw);
  } catch {
    throw new HttpError(400, "Invalid JSON request body");
  }
}

class HttpError extends Error {
  constructor(
    public readonly statusCode: number,
    message: string,
    public readonly details?: unknown
  ) {
    super(message);
  }
}

function parseOrThrow<T>(schema: z.ZodSchema<T>, data: unknown): T {
  const parsed = schema.safeParse(data);
  if (!parsed.success) {
    throw new HttpError(400, "Validation failed", parsed.error.flatten());
  }
  return parsed.data;
}

function getSingleHeader(req: IncomingMessage, name: string): string | undefined {
  const val = req.headers[name.toLowerCase()];
  if (typeof val === "string") return val.trim() || undefined;
  if (Array.isArray(val) && val.length > 0) return val[0]?.trim() || undefined;
  return undefined;
}

function resolveRequestAuth(
  req: IncomingMessage,
  router: AdaptiveRouter
): RequestAuthContext {
  const explicitKey = getSingleHeader(req, "x-ctx-api-key");
  const authHeader = getSingleHeader(req, "authorization");
  let bearerCtxKey: string | undefined;
  if (authHeader && /^Bearer\s+/i.test(authHeader)) {
    const token = authHeader.replace(/^Bearer\s+/i, "").trim();
    if (token.startsWith("ctx_live_")) {
      bearerCtxKey = token;
    }
  }

  const suppliedKey = explicitKey ?? bearerCtxKey;
  if (suppliedKey) {
    const verified = router.verifyApiKey(suppliedKey);
    if (!verified) {
      throw new HttpError(401, "Invalid or revoked API key");
    }
    return {
      authenticated: true,
      workspaceId: verified.workspaceId,
      apiKeyId: verified.id,
    };
  }

  const headerWorkspaceId = getSingleHeader(req, "x-ctx-workspace-id");
  return {
    authenticated: false,
    workspaceId: headerWorkspaceId,
    apiKeyId: null,
  };
}

export function createRouterServer(
  options: RouterServerOptions = {}
): RouterServerHandle {
  const router = options.router ?? new AdaptiveRouter(options.config);
  const startedAt = Date.now();
  const enableWatcher = options.enableWatcher ?? false;
  let watcher: RepoWatcher | null = null;
  const devbuddy = options.devbuddy ?? new DevBuddyBridge();
  const access = readAccessRules(
    options.adminToken ?? process.env.CTX_ADMIN_TOKEN,
    options.allowedOrigins ?? process.env.CTX_ALLOWED_ORIGINS
  );

  const getWatcherStatus = (): WatcherStatus => {
    if (watcher) {
      return watcher.getStatus();
    }
    return {
      watching: false,
      repoPath: router.getDefaultRepoPath(),
      lastChangedFile: null,
      lastIndexedAt: null,
      reindexCount: 0,
      lastReindexMs: 0,
    };
  };

  const server = http.createServer(async (req, res) => {
    setCorsHeaders(res, originAllowed(req, access) ? req.headers.origin : undefined);
    res.setHeader("X-Content-Type-Options", "nosniff");

    const method = req.method ?? "GET";
    const url = new URL(req.url ?? "/", "http://localhost");
    const pathname = url.pathname;

    if (method === "OPTIONS") {
      res.writeHead(204);
      res.end();
      return;
    }

    try {
      const caller = callerOf(req, access);
      if (pathname.startsWith("/api/") || pathname.startsWith("/v1/")) {
        if (caller === "blocked") {
          throw new HttpError(403, "This website may not use this server. To allow it, add its address to CTX_ALLOWED_ORIGINS.");
        }
        if (caller === "network" && pathname !== "/v1/chat/completions") {
          throw new HttpError(401, `Other computers need this server's admin token (${ADMIN_TOKEN_HEADER} header, CTX_ADMIN_TOKEN on the server).`);
        }
      }

      if (method === "GET" && pathname === "/health") {
        sendJson(res, 200, {
          status: "ok",
          version: SERVER_VERSION,
          uptimeMs: Date.now() - startedAt,
          // The watcher names a folder of this machine, which strangers need not know.
          ...(caller === "local" || caller === "admin" ? { watcher: getWatcherStatus() } : {}),
        });
        return;
      }

      if (method === "GET" && pathname === "/api/watch") {
        sendJson(res, 200, getWatcherStatus());
        return;
      }

      if (method === "GET" && pathname === "/api/workspaces") {
        sendJson(res, 200, { workspaces: router.listWorkspaces() });
        return;
      }

      if (method === "POST" && pathname === "/api/workspaces") {
        const body = parseOrThrow(
          CreateWorkspaceBodySchema,
          await readJsonBody(req)
        );
        const workspace = router.createWorkspace(body);
        sendJson(res, 201, { workspace });
        return;
      }

      const wsKeysMatch = /^\/api\/workspaces\/([^/]+)\/keys$/.exec(pathname);
      if (wsKeysMatch) {
        const workspaceId = decodeURIComponent(wsKeysMatch[1]);
        if (method === "GET") {
          const keys = router.listWorkspaceKeys(workspaceId);
          if (!keys) {
            sendJson(res, 404, { error: "Workspace not found", workspaceId });
            return;
          }
          sendJson(res, 200, { keys });
          return;
        }
        if (method === "POST") {
          const body = parseOrThrow(
            CreateKeyBodySchema,
            await readJsonBody(req)
          );
          const created = router.createWorkspaceKey(workspaceId, body);
          if (!created) {
            sendJson(res, 404, { error: "Workspace not found", workspaceId });
            return;
          }
          sendJson(res, 201, created);
          return;
        }
      }

      const wsKeyDeleteMatch =
        /^\/api\/workspaces\/([^/]+)\/keys\/([^/]+)$/.exec(pathname);
      if (wsKeyDeleteMatch && method === "DELETE") {
        const workspaceId = decodeURIComponent(wsKeyDeleteMatch[1]);
        const keyId = decodeURIComponent(wsKeyDeleteMatch[2]);
        const revoked = router.revokeWorkspaceKey(workspaceId, keyId);
        if (!revoked) {
          sendJson(res, 404, {
            error: "API key not found",
            workspaceId,
            keyId,
          });
          return;
        }
        sendJson(res, 200, { ok: true, keyId });
        return;
      }

      if (method === "GET" && pathname === "/api/config") {
        sendJson(res, 200, router.getConfig());
        return;
      }

      if (method === "POST" && pathname === "/api/config") {
        const body = parseOrThrow(
          ConfigUpdateBodySchema,
          await readJsonBody(req)
        );
        const updated = router.updateConfig(body);
        sendJson(res, 200, updated);
        return;
      }

      if (method === "POST" && pathname === "/api/config/test") {
        const result = await router.testProviderConnection();
        sendJson(res, 200, result);
        return;
      }

      if (method === "POST" && pathname === "/api/github/load") {
        const body = parseOrThrow(
          GitHubLoadBodySchema,
          await readJsonBody(req)
        );
        const result = await router.loadGitHubRepo(
          body.repoUrl,
          body.refresh ?? false
        );
        sendJson(res, 200, result);
        return;
      }

      if (method === "GET" && pathname === "/api/devbuddy/status") {
        sendJson(res, 200, devbuddy.status());
        return;
      }

      if (method === "POST" && (pathname === "/api/devbuddy/start" || pathname === "/api/devbuddy/stop")) {
        if (!localControlAllowed(req)) {
          sendJson(res, 403, { error: "DevBuddy can only be started or stopped from this machine's dashboard." });
          return;
        }
        sendJson(res, 200, pathname.endsWith("/start") ? await devbuddy.start() : await devbuddy.stop());
        return;
      }

      if (method === "GET" && pathname === "/api/perf/evidence") {
        const repoPath = url.searchParams.get("repoPath")?.trim() || router.getDefaultRepoPath();
        sendJson(res, 200, await listEvidence(repoPath));
        return;
      }

      if (method === "GET" && pathname === "/api/savings") {
        if (!localControlAllowed(req)) {
          sendJson(res, 403, { error: "Savings come from your own chat history, so only this computer's dashboard can read them." });
          return;
        }
        const repoPath = url.searchParams.get("repoPath")?.trim() || router.getDefaultRepoPath();
        const days = Math.min(90, Math.max(1, Number(url.searchParams.get("days")) || 7));
        const [report, recent] = await Promise.all([readReport(repoPath, days), readRecent().catch(() => null)]);
        sendJson(res, 200, { ...report, recent });
        return;
      }

      if (method === "GET" && pathname === "/api/audit") {
        if (!localControlAllowed(req)) {
          sendJson(res, 403, { error: "The audit comes from your own chat history, so only this computer's dashboard can read it." });
          return;
        }
        const repoPath = url.searchParams.get("repoPath")?.trim() || router.getDefaultRepoPath();
        const days = Math.min(90, Math.max(1, Math.floor(Number(url.searchParams.get("days"))) || 30));
        sendJson(res, 200, await readAudit(repoPath, days));
        return;
      }

      if (method === "GET" && pathname === "/api/security") {
        if (!localControlAllowed(req)) {
          sendJson(res, 403, { error: "This shows open holes of your app, so only this computer's dashboard can read it." });
          return;
        }
        sendJson(res, 200, readSecurity(url.searchParams.get("repoPath")?.trim() || router.getDefaultRepoPath()));
        return;
      }

      if (method === "GET" && pathname === "/api/telemetry") {
        const auth = resolveRequestAuth(req, router);
        const limitParam = url.searchParams.get("limit");
        const limit = limitParam ? Number(limitParam) : 50;
        const queryWorkspaceId = url.searchParams.get("workspaceId")?.trim();
        const effectiveWorkspaceId = auth.authenticated
          ? auth.workspaceId
          : queryWorkspaceId || auth.workspaceId || DEFAULT_WORKSPACE_ID;

        const telemetry = await router.getTelemetry(
          Number.isFinite(limit) && limit > 0 ? limit : 50,
          effectiveWorkspaceId
        );
        sendJson(res, 200, telemetry);
        return;
      }

      if (method === "GET" && pathname === "/api/calibration") {
        const auth = resolveRequestAuth(req, router);
        const limitParam = url.searchParams.get("limit");
        const limit = limitParam ? Number(limitParam) : 30;
        const queryWorkspaceId = url.searchParams.get("workspaceId")?.trim();
        const effectiveWorkspaceId = auth.authenticated
          ? auth.workspaceId
          : queryWorkspaceId || auth.workspaceId || DEFAULT_WORKSPACE_ID;

        const calibration = router.getCalibration(
          effectiveWorkspaceId,
          Number.isFinite(limit) && limit > 0 ? limit : 30
        );
        sendJson(res, 200, calibration);
        return;
      }

      if (method === "POST" && pathname === "/api/calibration/config") {
        const body = parseOrThrow(
          CalibrationConfigBodySchema,
          await readJsonBody(req)
        );
        const config = router.updateCalibrationConfig(body);
        sendJson(res, 200, { config });
        return;
      }

      if (method === "POST" && pathname === "/api/calibration/run") {
        const auth = resolveRequestAuth(req, router);
        const body = parseOrThrow(
          CalibrationRunBodySchema,
          await readJsonBody(req)
        );
        const effectiveWorkspaceId = auth.authenticated
          ? auth.workspaceId
          : body.workspaceId || auth.workspaceId || DEFAULT_WORKSPACE_ID;
        const result = await router.runShadowCalibration({
          ...body,
          workspaceId: effectiveWorkspaceId,
        });
        sendJson(res, 200, result);
        return;
      }

      if (method === "POST" && pathname === "/api/compile") {
        resolveRequestAuth(req, router);
        const body = parseOrThrow(CompileBodySchema, await readJsonBody(req));
        const result = await router.compile(body);
        sendJson(res, 200, result);
        return;
      }

      if (method === "POST" && pathname === "/api/expand") {
        const body = parseOrThrow(ExpandBodySchema, await readJsonBody(req));
        const { symbol } = await router.expandSymbol(body);
        if (!symbol) {
          sendJson(res, 404, {
            error: "Symbol not found",
            symbolId: body.symbolId,
          });
          return;
        }
        sendJson(res, 200, { symbol });
        return;
      }

      if (method === "POST" && pathname === "/api/simulate-route") {
        const auth = resolveRequestAuth(req, router);
        const body = parseOrThrow(
          SimulateRouteBodySchema,
          await readJsonBody(req)
        );
        const effectiveWorkspaceId = auth.authenticated
          ? auth.workspaceId
          : body.workspaceId || auth.workspaceId || DEFAULT_WORKSPACE_ID;
        const result = await router.simulateOrRoute({
          ...body,
          workspaceId: effectiveWorkspaceId,
          apiKeyId: auth.apiKeyId,
        });
        sendJson(res, 200, result);
        return;
      }

      if (method === "POST" && pathname === "/api/compare") {
        const auth = resolveRequestAuth(req, router);
        const body = parseOrThrow(CompareBodySchema, await readJsonBody(req));
        const effectiveWorkspaceId = auth.authenticated
          ? auth.workspaceId
          : body.workspaceId || auth.workspaceId || DEFAULT_WORKSPACE_ID;
        const result = await router.compare({
          ...body,
          workspaceId: effectiveWorkspaceId,
          apiKeyId: auth.apiKeyId,
        });
        sendJson(res, 200, result);
        return;
      }

      if (method === "POST" && pathname === "/v1/chat/completions") {
        const auth = resolveRequestAuth(req, router);
        if ((router.requireApiKey || caller === "network") && !auth.authenticated) {
          throw new HttpError(401, "Missing ctx_live_ API key");
        }
        const body = parseOrThrow(
          ChatCompletionsBodySchema,
          await readJsonBody(req)
        );
        const askedRepo = body.ctx_compile?.repoPath;
        if (caller === "network" && askedRepo && !sharedRepo(askedRepo, router.getDefaultRepoPath())) {
          throw new HttpError(403, "A workspace key can only ask about the project this server was started for.");
        }
        const effectiveWorkspaceId = auth.authenticated
          ? auth.workspaceId
          : body.ctx_compile?.workspaceId ||
            body.workspaceId ||
            auth.workspaceId ||
            DEFAULT_WORKSPACE_ID;
        const result = await router.handleChatCompletions(body, {
          workspaceId: effectiveWorkspaceId,
          apiKeyId: auth.apiKeyId,
        });
        sendJson(res, 200, result);
        return;
      }

      if (options.webDir && method === "GET" && (await serveWeb(res, options.webDir, pathname))) return;

      sendJson(res, 404, {
        error: "Not found",
        method,
        path: pathname,
      });
    } catch (err) {
      if (err instanceof HttpError) {
        sendJson(res, err.statusCode, {
          error: err.message,
          ...(err.details ? { details: err.details } : {}),
        });
        return;
      }

      if (err instanceof GitHubRepoValidationError) {
        sendJson(res, 400, { error: err.message });
        return;
      }

      const message =
        err instanceof Error ? err.message : "Internal server error";
      sendJson(res, 500, { error: message });
    }
  });

  const start = async (
    port = options.port ?? Number(process.env.PORT ?? 4100),
    host = options.host ?? process.env.HOST ?? "127.0.0.1"
  ): Promise<{ port: number; host: string; url: string }> => {
    await new Promise<void>((resolve, reject) => {
      server.once("error", reject);
      server.listen(port, host, () => {
        server.off("error", reject);
        resolve();
      });
    });
    if (enableWatcher && !watcher) {
      watcher = new RepoWatcher(
        router.getDefaultCompiler(),
        router.getDefaultRepoPath()
      );
      watcher.start();
    }
    const addr = server.address() as AddressInfo;
    const displayHost =
      addr.address === "0.0.0.0" || addr.address === "::"
        ? "localhost"
        : addr.address;
    return {
      port: addr.port,
      host: addr.address,
      url: `http://${displayHost}:${addr.port}`,
    };
  };

  const stop = async (): Promise<void> => {
    await devbuddy.stop();
    if (watcher) {
      watcher.close();
      watcher = null;
    }
    router.close();
    await new Promise<void>((resolve, reject) => {
      server.close((err) => {
        if (err) reject(err);
        else resolve();
      });
    });
  };

  return { server, router, getWatcherStatus, start, stop };
}
