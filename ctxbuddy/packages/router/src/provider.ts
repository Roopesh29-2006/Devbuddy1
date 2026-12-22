import {
  DEFAULT_FAST_MODEL,
  DEFAULT_FRONTIER_MODEL,
  type ProviderConfigUpdate,
  type ProviderId,
  type ProviderPreset,
  type ProviderTestResult,
  type RouterConfig,
  type SafeProviderConfig,
} from "./types.js";

export const PROVIDER_PRESETS: Record<ProviderId, ProviderPreset> = {
  gemini: {
    label: "Google Gemini",
    baseUrl: "https://generativelanguage.googleapis.com/v1beta/openai",
    fastModel: "gemini-2.5-flash",
    frontierModel: "gemini-2.5-pro",
    requiresApiKey: true,
  },
  openai: {
    label: "OpenAI",
    baseUrl: "https://api.openai.com/v1",
    fastModel: "gpt-4o-mini",
    frontierModel: "gpt-4o",
    requiresApiKey: true,
  },
  groq: {
    label: "Groq",
    baseUrl: "https://api.groq.com/openai/v1",
    fastModel: "llama-3.1-8b-instant",
    frontierModel: "llama-3.3-70b-versatile",
    requiresApiKey: true,
  },
  ollama: {
    label: "Local Ollama",
    baseUrl: "http://localhost:11434/v1",
    fastModel: "qwen2.5-coder:7b",
    frontierModel: "qwen2.5-coder:14b",
    requiresApiKey: false,
  },
  custom: {
    label: "Custom OpenAI-Compatible",
    baseUrl: "http://localhost:8000/v1",
    fastModel: "default-fast",
    frontierModel: "default-frontier",
    requiresApiKey: false,
  },
};

export function maskApiKey(apiKey?: string): string | null {
  const trimmed = apiKey?.trim();
  if (!trimmed) return null;
  if (trimmed.length <= 6) {
    return `••••${trimmed.slice(-2)}`;
  }
  const prefixMatch = /^(sk-|gsk_|AIza)/.exec(trimmed);
  const prefix = prefixMatch ? prefixMatch[1] : trimmed.slice(0, 2);
  const suffix = trimmed.slice(-4);
  return `${prefix}••••${suffix}`;
}

function inferInitialProvider(baseUrl?: string, fastModel?: string): ProviderId {
  const url = (baseUrl ?? "").toLowerCase();
  const model = (fastModel ?? "").toLowerCase();
  if (url.includes("11434") || url.includes("ollama")) return "ollama";
  if (url.includes("groq.com") || model.includes("llama")) return "groq";
  if (url.includes("api.openai.com") || model.startsWith("gpt-")) return "openai";
  if (url.includes("generativelanguage.googleapis.com") || model.includes("gemini")) {
    return "gemini";
  }
  if (url) return "custom";
  return "gemini";
}

export class RuntimeProviderConfig {
  private provider: ProviderId;
  private baseUrl: string;
  private fastModel: string;
  private frontierModel: string;
  /** Strictly in-memory; NEVER written to disk or telemetry. */
  private apiKey?: string;
  private upstreamFastUrl?: string;
  private upstreamFrontierUrl?: string;

  constructor(initial: RouterConfig = {}) {
    const envFastUrl = initial.upstreamFastUrl ?? process.env.UPSTREAM_FAST_URL;
    const envFrontierUrl =
      initial.upstreamFrontierUrl ?? process.env.UPSTREAM_FRONTIER_URL;
    const envFastModel = initial.fastModel ?? process.env.FAST_MODEL;
    const envFrontierModel = initial.frontierModel ?? process.env.FRONTIER_MODEL;
    const envApiKey = initial.apiKey ?? process.env.OPENAI_API_KEY;

    const inferred = inferInitialProvider(
      envFastUrl ?? envFrontierUrl,
      envFastModel
    );
    const preset = PROVIDER_PRESETS[inferred];

    this.provider = inferred;
    this.baseUrl = (envFastUrl ?? envFrontierUrl ?? preset.baseUrl).trim();
    this.fastModel = (envFastModel ?? preset.fastModel ?? DEFAULT_FAST_MODEL).trim();
    this.frontierModel = (
      envFrontierModel ??
      preset.frontierModel ??
      DEFAULT_FRONTIER_MODEL
    ).trim();
    this.apiKey = envApiKey?.trim() || undefined;
    this.upstreamFastUrl = envFastUrl?.trim() || undefined;
    this.upstreamFrontierUrl = envFrontierUrl?.trim() || undefined;
  }

  getFastModel(): string {
    return this.fastModel;
  }

  getFrontierModel(): string {
    return this.frontierModel;
  }

  getBaseUrlForTier(tier: "fast" | "frontier"): string {
    if (tier === "fast" && this.upstreamFastUrl) {
      return this.upstreamFastUrl;
    }
    if (tier === "frontier" && this.upstreamFrontierUrl) {
      return this.upstreamFrontierUrl;
    }
    return this.baseUrl;
  }

  getApiKey(): string | undefined {
    return this.apiKey;
  }

  isLiveModeReady(): boolean {
    if (!this.baseUrl) return false;
    const preset = PROVIDER_PRESETS[this.provider];
    if (!preset.requiresApiKey) {
      return true;
    }
    return Boolean(this.apiKey);
  }

  getSafeConfig(): SafeProviderConfig {
    return {
      provider: this.provider,
      baseUrl: this.baseUrl,
      fastModel: this.fastModel,
      frontierModel: this.frontierModel,
      hasApiKey: Boolean(this.apiKey),
      maskedApiKey: maskApiKey(this.apiKey),
      liveModeReady: this.isLiveModeReady(),
      presets: PROVIDER_PRESETS,
    };
  }

  update(patch: ProviderConfigUpdate): SafeProviderConfig {
    const switchingProvider =
      patch.provider !== undefined && patch.provider !== this.provider;

    if (patch.provider !== undefined) {
      this.provider = patch.provider;
      const preset = PROVIDER_PRESETS[patch.provider];
      if (switchingProvider) {
        if (patch.baseUrl === undefined) {
          this.baseUrl = preset.baseUrl;
          this.upstreamFastUrl = undefined;
          this.upstreamFrontierUrl = undefined;
        }
        if (patch.fastModel === undefined) {
          this.fastModel = preset.fastModel;
        }
        if (patch.frontierModel === undefined) {
          this.frontierModel = preset.frontierModel;
        }
      }
    }

    if (patch.baseUrl !== undefined) {
      this.baseUrl = patch.baseUrl.trim();
      this.upstreamFastUrl = undefined;
      this.upstreamFrontierUrl = undefined;
    }

    if (patch.fastModel !== undefined && patch.fastModel.trim().length > 0) {
      this.fastModel = patch.fastModel.trim();
    }

    if (
      patch.frontierModel !== undefined &&
      patch.frontierModel.trim().length > 0
    ) {
      this.frontierModel = patch.frontierModel.trim();
    }

    if (patch.clearApiKey === true) {
      this.apiKey = undefined;
    } else if (
      typeof patch.apiKey === "string" &&
      patch.apiKey.trim().length > 0
    ) {
      this.apiKey = patch.apiKey.trim();
    }

    return this.getSafeConfig();
  }

  async testConnection(): Promise<ProviderTestResult> {
    const start = performance.now();
    const preset = PROVIDER_PRESETS[this.provider];
    const elapsed = () => Math.max(1, Math.round(performance.now() - start));

    if (!this.baseUrl) {
      return {
        ok: false,
        message: "Base URL is not configured.",
        latencyMs: elapsed(),
      };
    }

    if (preset.requiresApiKey && !this.apiKey) {
      return {
        ok: false,
        message: `API key is required for ${preset.label}.`,
        latencyMs: elapsed(),
      };
    }

    const base = this.baseUrl.replace(/\/+$/, "");
    const headers: Record<string, string> = {
      "Content-Type": "application/json",
    };
    if (this.apiKey) {
      headers.Authorization = `Bearer ${this.apiKey}`;
    }

    try {
      const modelsUrl = base.endsWith("/models") ? base : `${base}/models`;
      const modelsRes = await fetch(modelsUrl, {
        method: "GET",
        headers,
        signal: AbortSignal.timeout(8_000),
      });

      if (modelsRes.ok) {
        return {
          ok: true,
          message: `Connected to ${preset.label} (${this.fastModel} / ${this.frontierModel})`,
          latencyMs: elapsed(),
          statusCode: modelsRes.status,
        };
      }

      if (modelsRes.status === 404 || modelsRes.status === 405) {
        const chatUrl = base.endsWith("/chat/completions")
          ? base
          : `${base}/chat/completions`;
        const chatRes = await fetch(chatUrl, {
          method: "POST",
          headers,
          body: JSON.stringify({
            model: this.fastModel,
            messages: [{ role: "user", content: "ping" }],
            max_tokens: 1,
          }),
          signal: AbortSignal.timeout(8_000),
        });

        if (chatRes.ok) {
          return {
            ok: true,
            message: `Connected to ${preset.label} via chat completions (${this.fastModel})`,
            latencyMs: elapsed(),
            statusCode: chatRes.status,
          };
        }

        const errText = await chatRes.text().catch(() => chatRes.statusText);
        return {
          ok: false,
          message: `Connection failed (HTTP ${chatRes.status}): ${errText.slice(0, 180)}`,
          latencyMs: elapsed(),
          statusCode: chatRes.status,
        };
      }

      const errText = await modelsRes.text().catch(() => modelsRes.statusText);
      return {
        ok: false,
        message: `Connection failed (HTTP ${modelsRes.status}): ${errText.slice(0, 180)}`,
        latencyMs: elapsed(),
        statusCode: modelsRes.status,
      };
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      return {
        ok: false,
        message: `Could not reach ${this.baseUrl}: ${msg}`,
        latencyMs: elapsed(),
      };
    }
  }
}
