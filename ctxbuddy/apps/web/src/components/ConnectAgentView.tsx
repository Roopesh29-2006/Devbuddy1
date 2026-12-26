import { useState, type ReactNode } from "react";

interface ConnectAgentViewProps {
  apiBaseUrl: string;
  onGoToSimpleMode: () => void;
}

const MCP_CONFIG_JSON = `{
  "mcpServers": {
    "ctx-compile": {
      "command": "node",
      "args": ["C:/path/to/CTXbuddy/packages/mcp-server/dist/index.js"]
    }
  }
}`;

const ROUTER_START_CMD = "node packages/router/dist/cli.js";
const SETUP_CMD = 'node packages/mcp-server/dist/cli.js setup "C:\\path\\to\\your-project"';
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
      className="min-h-11 min-w-20 shrink-0 cursor-pointer border-l border-line px-4 text-[0.9375rem] font-semibold"
    >
      <span aria-live="polite">{copied ? "Copied" : label}</span>
    </button>
  );
}

function Command({ text, children }: { text: string; children: ReactNode }) {
  return (
    <div>
      <p className="mb-2">{children}</p>
      <div className="flex items-stretch rounded-md bg-sheet">
        <code className="min-w-0 flex-1 self-center px-4 py-3 text-[13px] [overflow-wrap:anywhere]">{text}</code>
        <CopyButton text={text} />
      </div>
    </div>
  );
}

const ROW = "grid gap-x-12 gap-y-6 border-t border-line pt-8 max-lg:grid-cols-[minmax(0,1fr)] lg:grid-cols-[minmax(0,4fr)_minmax(0,7fr)]";

export function ConnectAgentView({
  apiBaseUrl,
  onGoToSimpleMode,
}: ConnectAgentViewProps) {
  const openaiBaseUrl = `${apiBaseUrl}/v1`;
  const dashboardOrigin =
    typeof window !== "undefined" ? window.location.origin : "http://localhost:5173";

  return (
    <main className="mx-auto w-full max-w-[1440px] flex-1 space-y-12 px-3 py-8 sm:px-[clamp(20px,4vw,56px)] lg:py-12">
      <div>
        <h1 className="ctx-title">Connect your AI coding agent</h1>
        <p className="mt-2 text-ink-2">Run these commands in the CTXbuddy folder. Start with the first one.</p>
      </div>

      <section className={ROW}>
        <div>
          <h2 className="text-xl font-semibold">Claude Code, in one project</h2>
          <p className="mt-2 text-ink-2">
            Your agent gets the tools that find code, and long command output is shortened for it. Start a new chat
            afterwards.
          </p>
        </div>
        <Command text={SETUP_CMD}>Set up one project</Command>
      </section>

      <section className={ROW}>
        <div>
          <h2 className="text-xl font-semibold">Claude, Cursor and Antigravity, on this computer</h2>
          <p className="mt-2 text-ink-2">This adds CTXbuddy to the settings of every one of these apps it finds, and keeps a backup.</p>
        </div>
        <div className="space-y-6">
          <Command text={INIT_MCP_CMD}>Connect the apps</Command>
          <Command text={INIT_MCP_DRY_RUN_CMD}>Only show what would change</Command>
        </div>
      </section>

      <section className={ROW}>
        <div>
          <h2 className="text-xl font-semibold">Another app that supports MCP</h2>
          <p className="mt-2 text-ink-2">
            Paste this into the app&apos;s MCP settings and correct the path. The agent then has <code>compile_context</code>,{" "}
            <code>expand_symbols</code> and the other tools.
          </p>
        </div>
        <div className="flex min-w-0 items-stretch rounded-md bg-sheet">
          <pre className="min-w-0 flex-1 overflow-x-auto p-4 text-[13px] leading-relaxed">{MCP_CONFIG_JSON}</pre>
          <CopyButton text={MCP_CONFIG_JSON} />
        </div>
      </section>

      <section className={ROW}>
        <div>
          <h2 className="text-xl font-semibold">A program that uses the OpenAI API</h2>
          <p className="mt-2 text-ink-2">
            Send its requests to this address. Each one gets the right code, goes to a fast or a stronger model, and its
            answer is checked for syntax errors.
          </p>
        </div>
        <div className="space-y-6">
          <Command text={openaiBaseUrl}>Base URL</Command>
          <Command text={ROUTER_START_CMD}>Start the server</Command>
          <Command text={DEV_LAUNCHER_CMD}>Start the server and this website, at {dashboardOrigin}</Command>
        </div>
      </section>

      <section className={ROW}>
        <div>
          <h2 className="text-xl font-semibold">An AI chat in your browser</h2>
          <p className="mt-2 text-ink-2">Nothing to set up. Find the code on the Simple page and paste the prompt into the chat.</p>
        </div>
        <div>
          <button type="button" onClick={onGoToSimpleMode} className="ctx-button">
            Open the Simple page
          </button>
        </div>
      </section>
    </main>
  );
}
