import { memo } from "react";
import { Handle, Position, type NodeProps, type Node } from "@xyflow/react";
import {
  Box,
  Braces,
  Code2,
  FileCode2,
  Hash,
  Layers,
  Variable,
} from "lucide-react";
import type { ResolutionTier, SymbolKind } from "../types";

export interface SymbolNodeData extends Record<string, unknown> {
  symbolId: string;
  name: string;
  kind: SymbolKind;
  filePath: string;
  startLine: number;
  endLine: number;
  tier: ResolutionTier | null;
  score: number | null;
  tokens: number;
  tokensFull: number;
  isSelected: boolean;
}

export type SymbolFlowNode = Node<SymbolNodeData, "symbolNode">;

function KindIcon({ kind, className }: { kind: SymbolKind; className?: string }) {
  switch (kind) {
    case "class":
      return <Box className={className} />;
    case "interface":
    case "type":
      return <Braces className={className} />;
    case "enum":
      return <Hash className={className} />;
    case "variable":
      return <Variable className={className} />;
    case "method":
      return <Layers className={className} />;
    case "function":
      return <Code2 className={className} />;
    default:
      return <FileCode2 className={className} />;
  }
}

function getBasename(filePath: string): string {
  const normalized = filePath.replace(/\\/g, "/");
  const parts = normalized.split("/");
  return parts[parts.length - 1] || normalized;
}

const TIER_STYLES: Record<
  "1" | "2" | "3" | "none",
  {
    card: string;
    badge: string;
    badgeText: string;
    bar: string;
    dot: string;
  }
> = {
  "1": {
    card: "border-ink bg-marker",
    badge: "bg-sheet text-ink border-ink/40",
    badgeText: "full",
    bar: "bg-ink",
    dot: "!bg-ink",
  },
  "2": {
    card: "border-ink/50 bg-marker-pale hover:border-ink",
    badge: "bg-sheet text-ink border-ink/30",
    badgeText: "shortened",
    bar: "bg-ink",
    dot: "!bg-ink",
  },
  "3": {
    card: "border-ink/30 bg-sheet hover:border-ink",
    badge: "bg-well text-ink-2 border-line",
    badgeText: "first line",
    bar: "bg-ink-2",
    dot: "!bg-ink-2",
  },
  none: {
    card: "border-zinc-700/60 bg-zinc-900/75 hover:border-zinc-500/80",
    badge: "bg-zinc-800/90 text-zinc-400 border-zinc-700/70",
    badgeText: "not sent",
    bar: "bg-zinc-600",
    dot: "!bg-zinc-500",
  },
};

export const SymbolNodeCard = memo(function SymbolNodeCard({
  data,
}: NodeProps<SymbolFlowNode>) {
  const tierKey = data.tier ? (String(data.tier) as "1" | "2" | "3") : "none";
  const style = TIER_STYLES[tierKey];
  const fileName = getBasename(data.filePath);
  const scorePct =
    data.score !== null ? Math.max(6, Math.min(100, Math.round(data.score * 100))) : 0;

  return (
    <div
      className={`group relative w-[236px] rounded-xl border px-3 py-2.5 transition-all duration-150 cursor-pointer select-none ${
        style.card
      } ${
        data.isSelected
          ? "ring-2 ring-white/85 ring-offset-1 ring-offset-ground scale-[1.02]"
          : ""
      }`}
    >
      <Handle
        type="target"
        position={Position.Top}
        className={`!h-2 !w-2 !border !border-zinc-950 ${style.dot}`}
      />

      {/* Top row: Kind + Tier badge */}
      <div className="flex items-center justify-between gap-2 mb-1.5">
        <div className="flex items-center gap-1.5 min-w-0">
          <KindIcon kind={data.kind} className="w-3.5 h-3.5 text-zinc-400 shrink-0" />
          <span className="text-xs font-medium text-zinc-400 truncate">
            {data.kind}
          </span>
        </div>
        <span
          className={`shrink-0 rounded-md border px-1.5 py-0.5 text-xs font-mono font-semibold ${style.badge}`}
        >
          {style.badgeText}
        </span>
      </div>

      {/* Symbol Name */}
      <div
        className="text-[13px] font-semibold text-zinc-100 truncate leading-tight mb-1"
        title={data.name}
      >
        <code>{data.name}</code>
      </div>

      {/* File path + line range + tokens */}
      <div className="flex items-center justify-between gap-2 text-xs text-zinc-300 font-mono">
        <span className="truncate" title={data.filePath}>
          {fileName}:{data.startLine}
        </span>
        <span className="shrink-0 text-zinc-300 tabular-nums">
          {data.tokens} tokens
        </span>
      </div>

      {/* Mini PageRank score bar */}
      {data.score !== null && (
        <div className="mt-2 flex items-center gap-2">
          <div className="h-1 flex-1 rounded-full bg-ink/15 overflow-hidden">
            <div
              className={`h-full rounded-full ${style.bar}`}
              style={{ width: `${scorePct}%` }}
            />
          </div>
          <span className="text-xs font-mono text-zinc-400 tabular-nums">
            {data.score.toFixed(2)}
          </span>
        </div>
      )}

      <Handle
        type="source"
        position={Position.Bottom}
        className={`!h-2 !w-2 !border !border-zinc-950 ${style.dot}`}
      />
    </div>
  );
});
