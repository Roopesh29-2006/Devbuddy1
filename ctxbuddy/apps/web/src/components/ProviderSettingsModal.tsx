import { useEffect, useRef, useState } from "react";
import {
  CheckCircle2,
  Cpu,
  Eye,
  EyeOff,
  KeyRound,
  Loader2,
  Lock,
  RotateCcw,
  Sparkles,
  Wifi,
  X,
  XCircle,
} from "lucide-react";
import type {
  ConfigTestResponse,
  ProviderConfigResponse,
  ProviderId,
  UpdateConfigPayload,
} from "../types";

interface ProviderSettingsModalProps {
  open: boolean;
  onClose: () => void;
  config: ProviderConfigResponse;
  backendOnline: boolean;
  onSaveConfig: (payload: UpdateConfigPayload) => Promise<ProviderConfigResponse>;
  onTestConnection: () => Promise<ConfigTestResponse>;
}

const PROVIDER_CARDS: Array<{
  id: ProviderId;
  title: string;
  subtitle: string;
  badge?: string;
}> = [
  {
    id: "gemini",
    title: "Google Gemini",
    subtitle: "Flash + Pro via OpenAI endpoint",
    badge: "Fast & Low Cost",
  },
  {
    id: "openai",
    title: "OpenAI",
    subtitle: "GPT-4o mini + GPT-4o",
  },
  {
    id: "groq",
    title: "Groq",
    subtitle: "Ultra-fast Llama 3.1 / 3.3",
    badge: "Sub-second",
  },
  {
    id: "ollama",
    title: "Local Ollama",
    subtitle: "Qwen 2.5 Coder on localhost",
    badge: "No Key Needed",
  },
  {
    id: "custom",
    title: "Custom OpenAI-Compatible",
    subtitle: "vLLM, LiteLLM, OpenRouter, etc.",
  },
];

export function ProviderSettingsModal({
  open,
  onClose,
  config,
  backendOnline,
  onSaveConfig,
  onTestConnection,
}: ProviderSettingsModalProps) {
  const [provider, setProvider] = useState<ProviderId>(config.provider);
  const [baseUrl, setBaseUrl] = useState<string>(config.baseUrl);
  const [fastModel, setFastModel] = useState<string>(config.fastModel);
  const [frontierModel, setFrontierModel] = useState<string>(config.frontierModel);
  const [apiKeyInput, setApiKeyInput] = useState<string>("");
  const [showKey, setShowKey] = useState<boolean>(false);

  const [isSaving, setIsSaving] = useState<boolean>(false);
  const [isTesting, setIsTesting] = useState<boolean>(false);
  const [isResetting, setIsResetting] = useState<boolean>(false);
  const [feedback, setFeedback] = useState<{
    kind: "success" | "error";
    text: string;
  } | null>(null);

  const wasOpenRef = useRef<boolean>(false);

  useEffect(() => {
    if (open && !wasOpenRef.current) {
      setProvider(config.provider);
      setBaseUrl(config.baseUrl);
      setFastModel(config.fastModel);
      setFrontierModel(config.frontierModel);
      setApiKeyInput("");
      setShowKey(false);
      setFeedback(null);
    }
    wasOpenRef.current = open;
  }, [open, config]);

  useEffect(() => {
    if (!open) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [open, onClose]);

  if (!open) return null;

  const selectedPreset = config.presets[provider];
  const requiresKey = selectedPreset?.requiresApiKey ?? provider !== "ollama";

  const handleSelectProvider = (next: ProviderId) => {
    setProvider(next);
    setFeedback(null);
    const preset = config.presets[next];
    if (preset) {
      setBaseUrl(preset.baseUrl);
      setFastModel(preset.fastModel);
      setFrontierModel(preset.frontierModel);
    }
  };

  const buildPayload = (): UpdateConfigPayload => {
    const payload: UpdateConfigPayload = {
      provider,
      baseUrl: baseUrl.trim() || undefined,
      fastModel: fastModel.trim() || undefined,
      frontierModel: frontierModel.trim() || undefined,
    };
    if (apiKeyInput.trim()) {
      payload.apiKey = apiKeyInput.trim();
    }
    return payload;
  };

  const handleSave = async () => {
    setIsSaving(true);
    setFeedback(null);
    try {
      const updated = await onSaveConfig(buildPayload());
      setApiKeyInput("");
      setFeedback({
        kind: "success",
        text: updated.liveModeReady
          ? `Saved! Live AI enabled via ${updated.provider} (${updated.fastModel} / ${updated.frontierModel}).`
          : `Saved provider settings. Add an API key to enable Live AI mode.`,
      });
    } catch (err) {
      setFeedback({
        kind: "error",
        text: err instanceof Error ? err.message : "Failed to save provider config",
      });
    } finally {
      setIsSaving(false);
    }
  };

  const handleTest = async () => {
    setIsTesting(true);
    setFeedback(null);
    try {
      // Persist current draft settings first so Test checks what the user entered
      await onSaveConfig(buildPayload());
      setApiKeyInput("");
      const res = await onTestConnection();
      setFeedback({
        kind: res.ok ? "success" : "error",
        text: `${res.message} (${res.latencyMs}ms${
          res.statusCode ? ` · HTTP ${res.statusCode}` : ""
        })`,
      });
    } catch (err) {
      setFeedback({
        kind: "error",
        text: err instanceof Error ? err.message : "Connection test failed",
      });
    } finally {
      setIsTesting(false);
    }
  };

  const handleResetToSimulation = async () => {
    setIsResetting(true);
    setFeedback(null);
    try {
      const resetTarget: ProviderId =
        provider === "ollama" || provider === "custom" ? "gemini" : provider;
      const preset = config.presets[resetTarget];
      await onSaveConfig({
        provider: resetTarget,
        baseUrl: preset?.baseUrl,
        fastModel: preset?.fastModel,
        frontierModel: preset?.frontierModel,
        clearApiKey: true,
      });
      setProvider(resetTarget);
      if (preset) {
        setBaseUrl(preset.baseUrl);
        setFastModel(preset.fastModel);
        setFrontierModel(preset.frontierModel);
      }
      setApiKeyInput("");
      setFeedback({
        kind: "success",
        text: "API key cleared from memory. Returned to free Simulation Mode.",
      });
    } catch (err) {
      setFeedback({
        kind: "error",
        text: err instanceof Error ? err.message : "Failed to reset config",
      });
    } finally {
      setIsResetting(false);
    }
  };

  const busy = isSaving || isTesting || isResetting;

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/75 backdrop-blur-sm p-4"
      onClick={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby="provider-modal-title"
        className="w-full max-w-2xl rounded-2xl border border-white/15 bg-[#0e0e13] shadow-[0_24px_80px_-12px_rgba(0,0,0,0.9)] overflow-hidden max-h-[92vh] flex flex-col"
      >
        {/* Header */}
        <div className="flex items-center justify-between gap-3 px-5 py-4 border-b border-white/10 bg-[#121218]">
          <div className="flex items-center gap-2.5">
            <div className="flex h-8 w-8 items-center justify-center rounded-lg border border-emerald-500/35 bg-emerald-500/15 text-emerald-400">
              <KeyRound className="w-4 h-4" />
            </div>
            <div>
              <h2
                id="provider-modal-title"
                className="text-sm font-semibold text-zinc-100"
              >
                AI Provider &amp; Live Keys
              </h2>
              <p className="text-xs text-zinc-400">
                Switch between Simulation Mode and live LLM routing (Gemini, OpenAI, Groq, Ollama, Custom).
              </p>
            </div>
          </div>

          <button
            type="button"
            onClick={onClose}
            className="rounded-lg p-1.5 text-zinc-400 hover:bg-white/[0.07] hover:text-white transition cursor-pointer"
            aria-label="Close modal"
          >
            <X className="w-4 h-4" />
          </button>
        </div>

        {/* Body */}
        <div className="flex-1 overflow-y-auto p-5 space-y-5">
          {!backendOnline && (
            <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-200">
              Local router backend is currently offline. Start{" "}
              <code className="font-mono text-amber-100">
                node packages/router/dist/cli.js
              </code>{" "}
              on port 4100 to save and test live AI provider keys.
            </div>
          )}

          {/* Provider Selector Cards */}
          <div className="space-y-2">
            <label className="block text-xs font-medium text-zinc-300">
              Select AI Provider
            </label>
            <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-2">
              {PROVIDER_CARDS.map((card) => {
                const selected = provider === card.id;
                return (
                  <button
                    key={card.id}
                    type="button"
                    onClick={() => handleSelectProvider(card.id)}
                    className={`flex flex-col justify-between rounded-xl border p-3 text-left transition cursor-pointer ${
                      selected
                        ? "border-emerald-500/60 bg-emerald-500/12 shadow-[0_0_20px_-8px_rgba(16,185,129,0.5)]"
                        : "border-white/10 bg-[#13131a] hover:border-white/25 hover:bg-white/[0.04]"
                    }`}
                  >
                    <div className="flex flex-wrap items-center justify-between gap-1.5">
                      <span className="text-xs font-semibold text-zinc-100 leading-tight">
                        {card.title}
                      </span>
                      {card.badge && (
                        <span className="whitespace-nowrap shrink-0 rounded border border-white/10 bg-white/[0.06] px-1.5 py-0.5 text-[9.5px] font-mono text-zinc-300">
                          {card.badge}
                        </span>
                      )}
                    </div>
                    <p className="mt-1.5 text-[11px] text-zinc-400 leading-snug">
                      {card.subtitle}
                    </p>
                  </button>
                );
              })}
            </div>
          </div>

          {/* API Key Input */}
          <div className="space-y-1.5">
            <div className="flex items-center justify-between gap-2">
              <label
                htmlFor="provider-api-key"
                className="text-xs font-medium text-zinc-300"
              >
                API Key {!requiresKey && <span className="text-zinc-500">(Optional for {provider})</span>}
              </label>
              {config.hasApiKey && config.maskedApiKey && (
                <span className="rounded border border-emerald-500/30 bg-emerald-500/10 px-2 py-0.5 font-mono text-[10.5px] text-emerald-300">
                  Saved: {config.maskedApiKey}
                </span>
              )}
            </div>

            <div className="relative flex items-center">
              <input
                id="provider-api-key"
                type={showKey ? "text" : "password"}
                value={apiKeyInput}
                onChange={(e) => setApiKeyInput(e.target.value)}
                placeholder={
                  !requiresKey
                    ? "Local Ollama runs locally — no API key needed"
                    : config.hasApiKey
                    ? "Leave blank to keep saved key, or paste a new key"
                    : "Paste your provider API key (e.g. AIza... or sk-...)"
                }
                autoComplete="off"
                className="w-full rounded-xl border border-white/12 bg-[#09090d] pl-3.5 pr-10 py-2.5 font-mono text-xs text-zinc-100 placeholder:text-zinc-500 focus:border-emerald-500/60 focus:outline-none focus:ring-2 focus:ring-emerald-500/15"
              />
              <button
                type="button"
                onClick={() => setShowKey((v) => !v)}
                className="absolute right-2.5 rounded p-1 text-zinc-500 hover:text-zinc-200 cursor-pointer"
                aria-label={showKey ? "Hide API key" : "Show API key"}
              >
                {showKey ? <EyeOff className="w-4 h-4" /> : <Eye className="w-4 h-4" />}
              </button>
            </div>

            <p className="flex items-center gap-1.5 text-[11px] text-zinc-400">
              <Lock className="w-3 h-3 text-emerald-400 shrink-0" />
              <span>
                Held in local server memory only — never written to disk or telemetry.
                {provider === "ollama" && " Local Ollama requires no API key."}
              </span>
            </p>
          </div>

          {/* Model & Base URL Fields */}
          <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <div className="space-y-1.5">
              <label
                htmlFor="provider-fast-model"
                className="text-xs font-medium text-zinc-300 flex items-center gap-1.5"
              >
                <Cpu className="w-3.5 h-3.5 text-emerald-400" />
                Fast Model (Simple Tasks)
              </label>
              <input
                id="provider-fast-model"
                type="text"
                value={fastModel}
                onChange={(e) => setFastModel(e.target.value)}
                className="w-full rounded-xl border border-white/12 bg-[#09090d] px-3 py-2 font-mono text-xs text-zinc-100 focus:border-emerald-500/60 focus:outline-none"
              />
            </div>

            <div className="space-y-1.5">
              <label
                htmlFor="provider-frontier-model"
                className="text-xs font-medium text-zinc-300 flex items-center gap-1.5"
              >
                <Sparkles className="w-3.5 h-3.5 text-violet-400" />
                Frontier Model (Complex / Escalated)
              </label>
              <input
                id="provider-frontier-model"
                type="text"
                value={frontierModel}
                onChange={(e) => setFrontierModel(e.target.value)}
                className="w-full rounded-xl border border-white/12 bg-[#09090d] px-3 py-2 font-mono text-xs text-zinc-100 focus:border-emerald-500/60 focus:outline-none"
              />
            </div>
          </div>

          <div className="space-y-1.5">
            <label
              htmlFor="provider-base-url"
              className="text-xs font-medium text-zinc-300"
            >
              OpenAI-Compatible Base URL
            </label>
            <input
              id="provider-base-url"
              type="text"
              value={baseUrl}
              onChange={(e) => setBaseUrl(e.target.value)}
              className="w-full rounded-xl border border-white/12 bg-[#09090d] px-3 py-2 font-mono text-xs text-zinc-300 focus:border-emerald-500/60 focus:outline-none"
            />
          </div>

          {/* Inline Test / Save Feedback */}
          {feedback && (
            <div
              className={`flex items-start gap-2 rounded-xl border px-3.5 py-2.5 text-xs ${
                feedback.kind === "success"
                  ? "border-emerald-500/35 bg-emerald-500/12 text-emerald-200"
                  : "border-rose-500/40 bg-rose-500/12 text-rose-200"
              }`}
            >
              {feedback.kind === "success" ? (
                <CheckCircle2 className="w-4 h-4 text-emerald-400 shrink-0 mt-0.5" />
              ) : (
                <XCircle className="w-4 h-4 text-rose-400 shrink-0 mt-0.5" />
              )}
              <span className="leading-relaxed">{feedback.text}</span>
            </div>
          )}
        </div>

        {/* Footer Actions */}
        <div className="flex flex-wrap items-center justify-between gap-2.5 px-5 py-3.5 border-t border-white/10 bg-[#121218]">
          <button
            type="button"
            onClick={() => void handleResetToSimulation()}
            disabled={busy || !backendOnline}
            className="flex items-center gap-1.5 rounded-lg border border-white/10 bg-white/[0.03] px-3 py-2 text-xs font-medium text-zinc-300 hover:bg-white/[0.08] hover:text-white transition cursor-pointer disabled:opacity-45"
          >
            {isResetting ? (
              <Loader2 className="w-3.5 h-3.5 animate-spin" />
            ) : (
              <RotateCcw className="w-3.5 h-3.5" />
            )}
            <span>Reset to Simulation</span>
          </button>

          <div className="flex items-center gap-2">
            <button
              type="button"
              onClick={() => void handleTest()}
              disabled={busy || !backendOnline}
              className="flex items-center gap-1.5 rounded-lg border border-white/15 bg-zinc-900 px-3.5 py-2 text-xs font-semibold text-zinc-200 hover:bg-zinc-800 hover:border-white/25 transition cursor-pointer disabled:opacity-45"
            >
              {isTesting ? (
                <Loader2 className="w-3.5 h-3.5 animate-spin text-cyan-400" />
              ) : (
                <Wifi className="w-3.5 h-3.5 text-cyan-400" />
              )}
              <span>Test Connection</span>
            </button>

            <button
              type="button"
              onClick={() => void handleSave()}
              disabled={busy || !backendOnline}
              className="flex items-center gap-1.5 rounded-lg bg-gradient-to-r from-emerald-500 to-cyan-500 px-4 py-2 text-xs font-semibold text-zinc-950 shadow-[0_0_20px_-6px_rgba(16,185,129,0.65)] hover:brightness-110 transition cursor-pointer disabled:opacity-45"
            >
              {isSaving ? (
                <Loader2 className="w-3.5 h-3.5 animate-spin" />
              ) : (
                <KeyRound className="w-3.5 h-3.5" />
              )}
              <span>Save &amp; Enable Live AI</span>
            </button>
          </div>
        </div>
      </div>
    </div>
  );
}
