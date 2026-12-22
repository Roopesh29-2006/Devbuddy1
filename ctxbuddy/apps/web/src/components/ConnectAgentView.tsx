import { useState } from "react";
import {
  ArrowRight,
  Check,
  Copy,
  MessageSquareText,
  Plug,
  Rocket,
  Server,
  Terminal,
} from "lucide-react";

interface ConnectAgentViewProps {
  apiBaseUrl: string;
  onGoToSimpleMode: () => void;
}

const MCP_CONFIG_JSON = `{
  "mcpServers": {
    "ctx-compile": {
      "command": "node",
      "args": ["c:/hackathons/COMPILER_FOR_AI/packages/mcp-server/dist/index.js"]
    }
  }
}`;

const ROUTER_START_CMD = "node packages/router/dist/cli.js";
const INIT_MCP_CMD = "npm run init:mcp";
const INIT_MCP_DRY_RUN_CMD = "node packages/mcp-server/dist/cli.js init --dry-run";
const DEV_LAUNCHER_CMD = "npm run dev";

function CopyButton({
  text,
  label = "Copy",
}: {
  text: string;
  label?: string;
}) {
  const [copied, setCopied] = useState(false);

  const handleCopy = async () => {
    try {
      await navigator.clipboard.writeText(text);
    } catch {
      const el = document.createElement("textarea");
      el.value = text;
      document.body.appendChild(el);
      el.select();
      document.execCommand("copy");
      document.body.removeChild(el);
    }
    setCopied(true);
    window.setTimeout(() => setCopied(false), 1800);
  };

  return (
    <button
      type="button"
      onClick={() => void handleCopy()}
      className={`inline-flex items-center gap-1.5 rounded-lg border px-3 py-1.5 text-xs font-semibold transition cursor-pointer shrink-0 ${
        copied
          ? "border-emerald-500/45 bg-emerald-500/15 text-emerald-300"
          : "border-white/15 bg-white/[0.05] text-zinc-200 hover:bg-white/[0.1] hover:text-white"
      }`}
    >
      {copied ? (
        <>
          <Check className="w-3.5 h-3.5 text-emerald-400" />
          <span>Copied</span>
        </>
      ) : (
        <>
          <Copy className="w-3.5 h-3.5" />
          <span>{label}</span>
        </>
      )}
    </button>
  );
}

export function ConnectAgentView({
  apiBaseUrl,
  onGoToSimpleMode,
}: ConnectAgentViewProps) {
  const openaiBaseUrl = `${apiBaseUrl}/v1`;
  const dashboardOrigin =
    typeof window !== "undefined" ? window.location.origin : "http://localhost:5173";

  return (
    <div data-scroll-container="true" className="flex-1 overflow-y-auto bg-[#09090b]">
      <div className="mx-auto max-w-4xl px-4 sm:px-6 py-8 space-y-6">
        {/* Heading */}
        <div className="space-y-1.5">
          <h2 className="text-xl sm:text-2xl font-semibold tracking-tight text-zinc-100">
            Connect Your AI Coding Agent
          </h2>
          <p className="text-sm text-zinc-400">
            Choose how you want to plug <span className="font-mono text-zinc-200">CTX//COMPILE</span> into your workflow — automatic via MCP, via our local OpenAI-compatible proxy, or zero-setup copy &amp; paste.
          </p>
        </div>

        {/* 1-Command Quick Setup Banner */}
        <section className="rounded-2xl border border-emerald-500/35 bg-gradient-to-br from-emerald-500/12 via-[#0f1614] to-[#101015] p-5 sm:p-6 space-y-4 shadow-[0_0_36px_-18px_rgba(16,185,129,0.45)]">
          <div className="flex items-start gap-3">
            <div className="flex h-10 w-10 items-center justify-center rounded-xl border border-emerald-500/40 bg-emerald-500/15 text-emerald-300 shrink-0">
              <Rocket className="w-5 h-5" />
            </div>
            <div>
              <div className="flex flex-wrap items-center gap-2">
                <h3 className="text-base font-semibold text-white">
                  1-Command Quick Setup
                </h3>
                <span className="rounded-full border border-emerald-500/40 bg-emerald-500/15 px-2.5 py-0.5 text-[11px] font-semibold text-emerald-200">
                  Fastest Way to Start
                </span>
              </div>
              <p className="mt-1 text-sm text-zinc-300">
                Automatically wire <span className="font-mono text-emerald-200">ctx-compile</span> into your AI coding editors or launch the full stack with live file watching in a single command.
              </p>
            </div>
          </div>

          <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
            {/* Auto-wire MCP */}
            <div className="rounded-xl border border-emerald-500/25 bg-[#080c0a] p-3.5 space-y-2.5">
              <div className="flex items-center justify-between gap-2">
                <span className="text-xs font-semibold text-zinc-200">
                  Auto-wire Antigravity / Claude / Cursor MCP
                </span>
                <CopyButton text={INIT_MCP_CMD} label="Copy" />
              </div>
              <div className="rounded-lg border border-white/[0.07] bg-[#0e1210] px-3 py-2 font-mono text-xs text-emerald-300">
                {INIT_MCP_CMD}
              </div>
              <div className="space-y-1.5 pt-0.5">
                <div className="flex items-center justify-between gap-2">
                  <span className="text-[11px] font-medium text-zinc-400">
                    Dry-run preview (no files modified)
                  </span>
                  <CopyButton text={INIT_MCP_DRY_RUN_CMD} label="Copy Dry-Run" />
                </div>
                <div className="rounded-lg border border-white/[0.06] bg-[#0d110f] px-3 py-2 font-mono text-[11px] text-zinc-300 break-all leading-relaxed">
                  {INIT_MCP_DRY_RUN_CMD}
                </div>
              </div>
            </div>

            {/* Start Full Stack */}
            <div className="rounded-xl border border-cyan-500/25 bg-[#080a0c] p-3.5 space-y-2.5 flex flex-col justify-between">
              <div className="space-y-2.5">
                <div className="flex items-center justify-between gap-2">
                  <span className="text-xs font-semibold text-zinc-200">
                    Start Full Stack (Router + Auto-Watcher + Dashboard)
                  </span>
                  <CopyButton text={DEV_LAUNCHER_CMD} label="Copy" />
                </div>
                <div className="rounded-lg border border-white/[0.07] bg-[#0e1114] px-3 py-2 font-mono text-xs text-cyan-300">
                  {DEV_LAUNCHER_CMD}
                </div>
              </div>
              <p className="text-[11px] text-zinc-400 leading-relaxed">
                Starts the live AST watcher on{" "}
                <code className="font-mono text-zinc-300">{apiBaseUrl}</code>. Open the dashboard at{" "}
                <code className="font-mono text-cyan-300">{dashboardOrigin}</code>{" "}
                (default <code className="font-mono text-zinc-300">http://localhost:5173</code>).
              </p>
            </div>
          </div>
        </section>

        {/* Card 1: Antigravity / Claude Code / Cursor (Automatic via MCP) */}
        <section className="rounded-2xl border border-emerald-500/25 bg-[#101015] p-5 sm:p-6 space-y-4">
          <div className="flex flex-wrap items-start justify-between gap-3">
            <div className="flex items-start gap-3">
              <div className="flex h-10 w-10 items-center justify-center rounded-xl border border-emerald-500/35 bg-emerald-500/12 text-emerald-400 shrink-0">
                <Plug className="w-5 h-5" />
              </div>
              <div>
                <div className="flex flex-wrap items-center gap-2">
                  <h3 className="text-base font-semibold text-zinc-100">
                    Antigravity / Claude Code / Cursor
                  </h3>
                  <span className="rounded-full border border-emerald-500/35 bg-emerald-500/15 px-2.5 py-0.5 text-[11px] font-semibold text-emerald-300">
                    Automatic via MCP
                  </span>
                </div>
                <p className="mt-1 text-sm text-zinc-400">
                  Your AI coding agent automatically gets{" "}
                  <code className="rounded bg-white/[0.06] px-1.5 py-0.5 font-mono text-xs text-emerald-300">
                    compile_context
                  </code>{" "}
                  and{" "}
                  <code className="rounded bg-white/[0.06] px-1.5 py-0.5 font-mono text-xs text-emerald-300">
                    expand_symbols
                  </code>{" "}
                  tools and stops wasting tokens reading whole files.
                </p>
              </div>
            </div>

            <CopyButton text={MCP_CONFIG_JSON} label="Copy JSON" />
          </div>

          <div className="rounded-xl border border-white/10 bg-[#07070a] overflow-hidden">
            <div className="flex items-center justify-between px-3.5 py-2 border-b border-white/[0.07] bg-[#0e0e13] font-mono text-[11px] text-zinc-400">
              <span>mcp_config.json</span>
              <span>Paste into your editor&apos;s MCP settings</span>
            </div>
            <pre className="overflow-x-auto p-4 font-mono text-xs leading-relaxed text-zinc-200">
              <code>{MCP_CONFIG_JSON}</code>
            </pre>
          </div>
        </section>

        {/* Card 2: Any OpenAI-Compatible Tool / SDK */}
        <section className="rounded-2xl border border-cyan-500/25 bg-[#101015] p-5 sm:p-6 space-y-4">
          <div className="flex items-start gap-3">
            <div className="flex h-10 w-10 items-center justify-center rounded-xl border border-cyan-500/35 bg-cyan-500/12 text-cyan-400 shrink-0">
              <Server className="w-5 h-5" />
            </div>
            <div>
              <div className="flex flex-wrap items-center gap-2">
                <h3 className="text-base font-semibold text-zinc-100">
                  Any OpenAI-Compatible Tool / SDK
                </h3>
                <span className="rounded-full border border-cyan-500/35 bg-cyan-500/15 px-2.5 py-0.5 text-[11px] font-semibold text-cyan-300">
                  Automatic Cost-Saving Proxy
                </span>
              </div>
              <p className="mt-1 text-sm text-zinc-400">
                Point any OpenAI SDK or coding CLI at our local router. Every request is automatically compiled, routed to a Fast or Frontier model based on complexity, and syntax-checked before returning.
              </p>
            </div>
          </div>

          <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
            {/* Base URL */}
            <div className="rounded-xl border border-white/10 bg-[#07070a] p-3.5 space-y-2">
              <div className="flex items-center justify-between gap-2">
                <span className="text-xs font-medium text-zinc-400">
                  OpenAI Base URL
                </span>
                <CopyButton text={openaiBaseUrl} label="Copy URL" />
              </div>
              <div className="rounded-lg border border-white/[0.06] bg-[#0e0e13] px-3 py-2 font-mono text-xs text-cyan-300 truncate">
                {openaiBaseUrl}
              </div>
            </div>

            {/* Start Command */}
            <div className="rounded-xl border border-white/10 bg-[#07070a] p-3.5 space-y-2">
              <div className="flex items-center justify-between gap-2">
                <span className="text-xs font-medium text-zinc-400 flex items-center gap-1.5">
                  <Terminal className="w-3.5 h-3.5 text-zinc-500" />
                  Start Local Proxy
                </span>
                <CopyButton text={ROUTER_START_CMD} label="Copy Cmd" />
              </div>
              <div className="rounded-lg border border-white/[0.06] bg-[#0e0e13] px-3 py-2 font-mono text-xs text-zinc-200 truncate">
                {ROUTER_START_CMD}
              </div>
            </div>
          </div>
        </section>

        {/* Card 3: Zero-Setup Copy & Paste */}
        <section className="rounded-2xl border border-white/10 bg-[#101015] p-5 sm:p-6 flex flex-col sm:flex-row sm:items-center justify-between gap-4">
          <div className="flex items-start gap-3">
            <div className="flex h-10 w-10 items-center justify-center rounded-xl border border-violet-500/35 bg-violet-500/12 text-violet-300 shrink-0">
              <MessageSquareText className="w-5 h-5" />
            </div>
            <div>
              <div className="flex flex-wrap items-center gap-2">
                <h3 className="text-base font-semibold text-zinc-100">
                  Zero-Setup Copy &amp; Paste
                </h3>
                <span className="rounded-full border border-white/15 bg-white/[0.05] px-2.5 py-0.5 text-[11px] font-medium text-zinc-300">
                  No Config Needed
                </span>
              </div>
              <p className="mt-1 text-sm text-zinc-400">
                Using ChatGPT, Gemini, or Claude in your browser? Just use{" "}
                <strong className="text-zinc-200">Simple Mode</strong> to gather the exact code snippets and paste the ready-made prompt right into chat.
              </p>
            </div>
          </div>

          <button
            type="button"
            onClick={onGoToSimpleMode}
            className="inline-flex items-center justify-center gap-2 rounded-xl bg-zinc-100 px-4 py-2.5 text-sm font-semibold text-zinc-950 hover:bg-white transition cursor-pointer shrink-0"
          >
            <span>Open Simple Mode</span>
            <ArrowRight className="w-4 h-4" />
          </button>
        </section>
      </div>
    </div>
  );
}
