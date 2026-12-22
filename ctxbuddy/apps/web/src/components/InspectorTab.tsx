import { useState } from "react";
import {
  Check,
  Code2,
  Copy,
  Expand,
  FileCode2,
  Loader2,
  Package,
  Sparkles,
} from "lucide-react";
import type {
  CompiledItem,
  CompileResult,
  ExpandedSymbol,
  GraphSnapshotNode,
} from "../types";

interface InspectorTabProps {
  compile: CompileResult;
  selectedItem: CompiledItem | null;
  selectedGraphNode: GraphSnapshotNode | null;
  expandedSymbol: ExpandedSymbol | null;
  isExpanding: boolean;
  expandError: string | null;
  onExpandSymbol: (symbolId: string) => void;
  onSelectSymbol: (symbolId: string) => void;
}

function TierPill({ tier }: { tier: 1 | 2 | 3 | null }) {
  if (tier === 1) {
    return (
      <span className="rounded-md border border-emerald-500/40 bg-emerald-500/15 px-2 py-0.5 font-mono text-[10.5px] font-semibold text-emerald-300">
        TIER 1 • FULL BODY
      </span>
    );
  }
  if (tier === 2) {
    return (
      <span className="rounded-md border border-amber-500/40 bg-amber-500/15 px-2 py-0.5 font-mono text-[10.5px] font-semibold text-amber-300">
        TIER 2 • SIGNATURE
      </span>
    );
  }
  if (tier === 3) {
    return (
      <span className="rounded-md border border-sky-500/40 bg-sky-500/15 px-2 py-0.5 font-mono text-[10.5px] font-semibold text-sky-300">
        TIER 3 • TYPE STUB
      </span>
    );
  }
  return (
    <span className="rounded-md border border-zinc-700 bg-zinc-800 px-2 py-0.5 font-mono text-[10.5px] font-semibold text-zinc-400">
      PRUNED
    </span>
  );
}

export function InspectorTab({
  compile,
  selectedItem,
  selectedGraphNode,
  expandedSymbol,
  isExpanding,
  expandError,
  onExpandSymbol,
  onSelectSymbol,
}: InspectorTabProps) {
  const [copiedCode, setCopiedCode] = useState(false);
  const [copiedPacket, setCopiedPacket] = useState(false);
  const [showPacket, setShowPacket] = useState(false);

  const activeId = selectedItem?.symbolId ?? selectedGraphNode?.id ?? null;
  const activeName = selectedItem?.name ?? selectedGraphNode?.name ?? null;
  const activeFile = selectedItem?.filePath ?? selectedGraphNode?.filePath ?? "";
  const activeStartLine = selectedItem?.startLine ?? selectedGraphNode?.startLine ?? 1;
  const activeEndLine = selectedItem?.endLine ?? selectedGraphNode?.endLine ?? 1;
  const isShowingExpanded =
    expandedSymbol !== null && activeId !== null && expandedSymbol.id === activeId;

  const displayedCode = isShowingExpanded
    ? expandedSymbol.body
    : selectedItem?.content ??
      "// Pruned from compiled packet to save tokens.\n// Click 'Expand Full Source' to hydrate on demand via /api/expand.";

  const handleCopy = async (text: string, which: "code" | "packet") => {
    try {
      await navigator.clipboard.writeText(text);
      if (which === "code") {
        setCopiedCode(true);
        window.setTimeout(() => setCopiedCode(false), 1600);
      } else {
        setCopiedPacket(true);
        window.setTimeout(() => setCopiedPacket(false), 1600);
      }
    } catch {
      // Clipboard API unavailable in non-secure context
    }
  };

  return (
    <div className="flex h-full flex-col overflow-hidden">
      {/* Sub-mode switch: Selected Symbol vs Full Compiled Packet */}
      <div className="flex items-center justify-between gap-2 px-4 py-2.5 border-b border-white/[0.07] bg-[#0e0e13]">
        <div className="flex items-center gap-1 rounded-lg bg-zinc-900/90 p-0.5 border border-white/10">
          <button
            type="button"
            onClick={() => setShowPacket(false)}
            className={`flex items-center gap-1.5 rounded-md px-2.5 py-1 text-xs font-medium transition cursor-pointer ${
              !showPacket
                ? "bg-zinc-800 text-white shadow-sm"
                : "text-zinc-400 hover:text-zinc-200"
            }`}
          >
            <Code2 className="w-3.5 h-3.5 text-emerald-400" />
            <span>Symbol Inspector</span>
          </button>
          <button
            type="button"
            onClick={() => setShowPacket(true)}
            className={`flex items-center gap-1.5 rounded-md px-2.5 py-1 text-xs font-medium transition cursor-pointer ${
              showPacket
                ? "bg-zinc-800 text-white shadow-sm"
                : "text-zinc-400 hover:text-zinc-200"
            }`}
          >
            <Package className="w-3.5 h-3.5 text-cyan-400" />
            <span>Compiled Packet</span>
          </button>
        </div>

        {showPacket ? (
          <button
            type="button"
            onClick={() => handleCopy(compile.formattedPacket, "packet")}
            className="flex items-center gap-1.5 rounded-md border border-white/10 bg-white/[0.04] px-2.5 py-1 text-[11px] font-mono text-zinc-300 hover:bg-white/[0.08] hover:text-white transition cursor-pointer"
          >
            {copiedPacket ? (
              <>
                <Check className="w-3.5 h-3.5 text-emerald-400" />
                <span className="text-emerald-300">Copied</span>
              </>
            ) : (
              <>
                <Copy className="w-3.5 h-3.5" />
                <span>Copy Packet</span>
              </>
            )}
          </button>
        ) : (
          <span className="font-mono text-[11px] text-zinc-500">
            {compile.items.length} packed symbols
          </span>
        )}
      </div>

      {showPacket ? (
        /* Compiled Packet Preview */
        <div className="flex-1 flex flex-col overflow-hidden p-4 gap-3">
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-white/10 bg-[#121218] px-3 py-2 text-xs">
            <div className="flex items-center gap-2">
              <Sparkles className="w-3.5 h-3.5 text-emerald-400" />
              <span className="font-medium text-zinc-200">
                Ready-to-Inject LLM Context Packet
              </span>
            </div>
            <div className="flex items-center gap-2 font-mono text-[11px] text-zinc-400">
              <span className="text-emerald-300 font-semibold">
                {compile.usedTokens.toLocaleString()} tok
              </span>
              <span>•</span>
              <span>{compile.savingsPercent.toFixed(1)}% compressed</span>
            </div>
          </div>

          <pre className="flex-1 overflow-auto rounded-xl border border-white/10 bg-[#08080b] p-3.5 font-mono text-[11.5px] leading-relaxed text-zinc-300 whitespace-pre-wrap break-words">
            {compile.formattedPacket}
          </pre>
        </div>
      ) : (
        /* Symbol Inspector */
        <div className="flex-1 overflow-y-auto p-4 space-y-4">
          {activeId && activeName ? (
            <>
              {/* Metadata Card */}
              <div className="rounded-xl border border-white/10 bg-[#121218] p-3.5 space-y-3">
                <div className="flex items-start justify-between gap-2">
                  <div className="min-w-0">
                    <div className="flex items-center gap-2 flex-wrap">
                      <TierPill tier={selectedItem?.tier ?? null} />
                      {isShowingExpanded && (
                        <span className="rounded-md border border-cyan-500/35 bg-cyan-500/12 px-2 py-0.5 font-mono text-[10px] font-semibold text-cyan-300">
                          EXPANDED SOURCE
                        </span>
                      )}
                    </div>
                    <h3 className="mt-2 font-mono text-sm font-bold text-zinc-100 break-all">
                      {activeName}
                    </h3>
                    <div className="mt-1 flex items-center gap-1.5 font-mono text-[11px] text-zinc-400">
                      <FileCode2 className="w-3.5 h-3.5 text-zinc-500 shrink-0" />
                      <span className="truncate" title={activeFile}>
                        {activeFile}:{activeStartLine}-{activeEndLine}
                      </span>
                    </div>
                  </div>
                </div>

                {/* Metrics Grid */}
                <div className="grid grid-cols-3 gap-2">
                  <div className="rounded-lg border border-white/[0.07] bg-[#0b0b0f] px-2.5 py-2">
                    <div className="text-[10px] font-mono uppercase text-zinc-500">
                      PageRank
                    </div>
                    <div className="mt-0.5 font-mono text-sm font-semibold text-zinc-100 tabular-nums">
                      {selectedItem ? selectedItem.score.toFixed(3) : "—"}
                    </div>
                  </div>
                  <div className="rounded-lg border border-white/[0.07] bg-[#0b0b0f] px-2.5 py-2">
                    <div className="text-[10px] font-mono uppercase text-zinc-500">
                      Packed Tok
                    </div>
                    <div className="mt-0.5 font-mono text-sm font-semibold text-emerald-300 tabular-nums">
                      {selectedItem ? selectedItem.tokens : 0}
                    </div>
                  </div>
                  <div className="rounded-lg border border-white/[0.07] bg-[#0b0b0f] px-2.5 py-2">
                    <div className="text-[10px] font-mono uppercase text-zinc-500">
                      Full Tok
                    </div>
                    <div className="mt-0.5 font-mono text-sm font-semibold text-zinc-300 tabular-nums">
                      {expandedSymbol?.tokensFull ??
                        selectedGraphNode?.tokensFull ??
                        selectedItem?.tokens ??
                        "—"}
                    </div>
                  </div>
                </div>

                {selectedItem?.reason && (
                  <div className="rounded-lg border border-white/[0.06] bg-white/[0.02] px-3 py-2 text-xs text-zinc-300">
                    <span className="font-mono text-[10px] uppercase tracking-wider text-zinc-500 block mb-0.5">
                      Selection Rationale
                    </span>
                    {selectedItem.reason}
                  </div>
                )}

                {/* Expand Full Source Action */}
                <div className="flex items-center justify-between gap-2 pt-0.5">
                  <button
                    type="button"
                    onClick={() => onExpandSymbol(activeId)}
                    disabled={isExpanding}
                    className="flex items-center gap-1.5 rounded-lg border border-emerald-500/35 bg-emerald-500/12 px-3 py-1.5 text-xs font-semibold text-emerald-200 hover:bg-emerald-500/20 transition cursor-pointer disabled:opacity-50"
                  >
                    {isExpanding ? (
                      <Loader2 className="w-3.5 h-3.5 animate-spin" />
                    ) : (
                      <Expand className="w-3.5 h-3.5" />
                    )}
                    <span>
                      {isShowingExpanded ? "Re-fetch Full Source" : "Expand Full Source"}
                    </span>
                  </button>

                  <button
                    type="button"
                    onClick={() => handleCopy(displayedCode, "code")}
                    className="flex items-center gap-1.5 rounded-lg border border-white/10 bg-white/[0.03] px-2.5 py-1.5 text-[11px] font-mono text-zinc-300 hover:bg-white/[0.07] transition cursor-pointer"
                  >
                    {copiedCode ? (
                      <>
                        <Check className="w-3.5 h-3.5 text-emerald-400" />
                        <span className="text-emerald-300">Copied</span>
                      </>
                    ) : (
                      <>
                        <Copy className="w-3.5 h-3.5" />
                        <span>Copy</span>
                      </>
                    )}
                  </button>
                </div>

                {expandError && (
                  <div className="rounded-lg border border-rose-500/30 bg-rose-500/10 px-2.5 py-1.5 text-[11px] font-mono text-rose-300">
                    {expandError}
                  </div>
                )}
              </div>

              {/* Code Preview */}
              <div className="rounded-xl border border-white/10 bg-[#08080b] overflow-hidden">
                <div className="flex items-center justify-between px-3 py-1.5 border-b border-white/[0.07] bg-[#0e0e13] text-[10.5px] font-mono text-zinc-400">
                  <span>
                    {isShowingExpanded
                      ? "Full AST Symbol Body (/api/expand)"
                      : selectedItem
                      ? `Tier ${selectedItem.tier} Compiled Representation`
                      : "Pruned Symbol"}
                  </span>
                  <span>
                    L{activeStartLine}–{activeEndLine}
                  </span>
                </div>
                <pre className="max-h-[300px] overflow-auto p-3.5 font-mono text-[11.5px] leading-relaxed text-zinc-200">
                  <code>{displayedCode}</code>
                </pre>
              </div>
            </>
          ) : (
            <div className="rounded-xl border border-dashed border-white/15 bg-[#101015] p-6 text-center text-xs text-zinc-400">
              Click any node in the AST Dependency Graph to inspect its Tier, PageRank score, and source code.
            </div>
          )}

          {/* Quick Symbol Picker List */}
          <div>
            <div className="mb-2 flex items-center justify-between">
              <span className="font-mono text-[10.5px] uppercase tracking-wider text-zinc-500">
                Packed Context Symbols ({compile.items.length})
              </span>
              <span className="font-mono text-[10.5px] text-zinc-500">
                Click to focus
              </span>
            </div>
            <div className="space-y-1.5">
              {compile.items.map((item) => {
                const isSelected = item.symbolId === activeId;
                const badgeColor =
                  item.tier === 1
                    ? "text-emerald-300 bg-emerald-500/15 border-emerald-500/30"
                    : item.tier === 2
                    ? "text-amber-300 bg-amber-500/15 border-amber-500/30"
                    : "text-sky-300 bg-sky-500/15 border-sky-500/30";
                return (
                  <button
                    key={item.symbolId}
                    type="button"
                    onClick={() => onSelectSymbol(item.symbolId)}
                    className={`w-full flex items-center justify-between gap-2 rounded-lg border px-2.5 py-2 text-left transition cursor-pointer ${
                      isSelected
                        ? "border-white/30 bg-white/[0.08]"
                        : "border-white/[0.07] bg-[#101015] hover:border-white/15 hover:bg-white/[0.04]"
                    }`}
                  >
                    <div className="flex items-center gap-2 min-w-0">
                      <span
                        className={`shrink-0 rounded border px-1.5 py-0.5 font-mono text-[10px] font-semibold ${badgeColor}`}
                      >
                        T{item.tier}
                      </span>
                      <span className="font-mono text-xs text-zinc-200 truncate">
                        {item.name}
                      </span>
                    </div>
                    <div className="flex items-center gap-2 shrink-0 font-mono text-[11px] text-zinc-400 tabular-nums">
                      <span>{item.tokens}t</span>
                      <span className="text-zinc-600">|</span>
                      <span className="text-zinc-300">{item.score.toFixed(2)}</span>
                    </div>
                  </button>
                );
              })}
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
