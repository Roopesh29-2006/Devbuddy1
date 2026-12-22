import { useEffect, useMemo, useState } from "react";
import {
  Background,
  BackgroundVariant,
  Controls,
  MarkerType,
  MiniMap,
  ReactFlow,
  ReactFlowProvider,
  useReactFlow,
  type Edge,
} from "@xyflow/react";
import { Crosshair, Eye, EyeOff, Maximize2, Network } from "lucide-react";
import type {
  CompileResult,
  EdgeKind,
  GraphEdge,
  GraphSnapshot,
  ResolutionTier,
} from "../types";
import { SymbolNodeCard, type SymbolFlowNode } from "./SymbolNodeCard";

interface AstGraphViewProps {
  compile: CompileResult;
  graph: GraphSnapshot;
  selectedSymbolId: string | null;
  onSelectSymbol: (symbolId: string) => void;
}

const nodeTypes = {
  symbolNode: SymbolNodeCard,
};

const EDGE_STYLE_CONFIG: Record<
  EdgeKind,
  { color: string; strokeDasharray?: string; animated: boolean; label: string; width: number }
> = {
  calls: {
    color: "#10b981",
    animated: true,
    label: "calls",
    width: 1.9,
  },
  references_type: {
    color: "#38bdf8",
    strokeDasharray: "5 4",
    animated: false,
    label: "type ref",
    width: 1.5,
  },
  imports: {
    color: "#71717a",
    animated: false,
    label: "imports",
    width: 1.3,
  },
  git_cochange: {
    color: "#a855f7",
    strokeDasharray: "2 4",
    animated: false,
    label: "git co-change",
    width: 1.65,
  },
};

const NODE_WIDTH = 236;
const H_GAP = 48;
const V_GAP = 132;
const TIER_BAND_GAP = 62;

function getColumnsForTier(count: number, tier: "1" | "2" | "3" | "none"): number {
  if (count <= 1) return 1;
  if (tier === "1") return Math.min(5, count);
  return Math.min(8, Math.max(4, Math.ceil(Math.sqrt(count * 1.9))));
}

function buildFlowElements(
  compile: CompileResult,
  graph: GraphSnapshot,
  selectedSymbolId: string | null,
  showUnselected: boolean
): { nodes: SymbolFlowNode[]; edges: Edge[]; hiddenCount: number } {
  const itemById = new Map(compile.items.map((item) => [item.symbolId, item]));
  const snapshotById = new Map(graph.nodes.map((node) => [node.id, node]));

  // Always include every compiled item (even if not in graph.nodes)
  const tierBuckets: Record<"1" | "2" | "3" | "none", SymbolFlowNode[]> = {
    "1": [],
    "2": [],
    "3": [],
    none: [],
  };

  for (const item of compile.items) {
    const snap = snapshotById.get(item.symbolId);
    const tierKey = String(item.tier) as "1" | "2" | "3";
    tierBuckets[tierKey].push({
      id: item.symbolId,
      type: "symbolNode",
      position: { x: 0, y: 0 },
      data: {
        symbolId: item.symbolId,
        name: item.name,
        kind: item.kind,
        filePath: item.filePath,
        startLine: item.startLine,
        endLine: item.endLine,
        tier: item.tier,
        score: item.score,
        tokens: item.tokens,
        tokensFull: snap?.tokensFull ?? item.tokens,
        isSelected: selectedSymbolId === item.symbolId,
      },
    });
  }

  // Optionally include unselected context nodes (prioritizing nodes adjacent to compiled symbols)
  const unselectedAll = graph.nodes.filter((n) => !itemById.has(n.id));
  const adjacentIds = new Set<string>();
  for (const e of graph.edges) {
    if (itemById.has(e.from) && !itemById.has(e.to)) adjacentIds.add(e.to);
    if (itemById.has(e.to) && !itemById.has(e.from)) adjacentIds.add(e.from);
  }

  const MAX_UNSELECTED = 16;
  if (showUnselected) {
    const sortedUnselected = [...unselectedAll].sort((a, b) => {
      const aAdj = adjacentIds.has(a.id) ? 1 : 0;
      const bAdj = adjacentIds.has(b.id) ? 1 : 0;
      if (aAdj !== bAdj) return bAdj - aAdj;
      return b.tokensFull - a.tokensFull;
    });

    for (const snap of sortedUnselected.slice(0, MAX_UNSELECTED)) {
      tierBuckets.none.push({
        id: snap.id,
        type: "symbolNode",
        position: { x: 0, y: 0 },
        data: {
          symbolId: snap.id,
          name: snap.name,
          kind: snap.kind,
          filePath: snap.filePath,
          startLine: snap.startLine,
          endLine: snap.endLine,
          tier: null,
          score: null,
          tokens: snap.tokensFull,
          tokensFull: snap.tokensFull,
          isSelected: selectedSymbolId === snap.id,
        },
      });
    }
  }

  // Sort within each compiled tier by score descending, then filePath for clean clustering
  (["1", "2", "3"] as const).forEach((k) => {
    tierBuckets[k].sort((a, b) => {
      const scoreDiff = (b.data.score ?? 0) - (a.data.score ?? 0);
      if (Math.abs(scoreDiff) > 0.01) return scoreDiff;
      return a.data.filePath.localeCompare(b.data.filePath);
    });
  });

  // Assign deterministic non-overlapping centered row positions
  const laidOutNodes: SymbolFlowNode[] = [];
  let cursorY = 30;
  const bucketOrder: Array<"1" | "2" | "3" | "none"> = ["1", "2", "3", "none"];

  for (const key of bucketOrder) {
    const list = tierBuckets[key];
    if (list.length === 0) continue;

    const perRow = getColumnsForTier(list.length, key);
    const totalRows = Math.ceil(list.length / perRow);

    for (let r = 0; r < totalRows; r++) {
      const rowSlice = list.slice(r * perRow, (r + 1) * perRow);
      const rowWidth = rowSlice.length * NODE_WIDTH + (rowSlice.length - 1) * H_GAP;
      const startX = -rowWidth / 2;

      rowSlice.forEach((node, idx) => {
        node.position = {
          x: Math.round(startX + idx * (NODE_WIDTH + H_GAP)),
          y: Math.round(cursorY),
        };
        laidOutNodes.push(node);
      });

      cursorY += V_GAP;
    }

    cursorY += TIER_BAND_GAP;
  }

  const visibleIds = new Set(laidOutNodes.map((n) => n.id));
  const rawEdges: GraphEdge[] = showUnselected
    ? [...compile.activeEdges, ...graph.edges]
    : compile.activeEdges.length > 0
    ? compile.activeEdges
    : graph.edges;

  const seenEdgeKeys = new Set<string>();
  const flowEdges: Edge[] = [];

  for (const edge of rawEdges) {
    if (!visibleIds.has(edge.from) || !visibleIds.has(edge.to)) continue;
    if (edge.from === edge.to) continue;
    const dedupKey = `${edge.from}->${edge.to}:${edge.kind}`;
    if (seenEdgeKeys.has(dedupKey)) continue;
    seenEdgeKeys.add(dedupKey);

    const cfg = EDGE_STYLE_CONFIG[edge.kind] ?? EDGE_STYLE_CONFIG.imports;
    const touchesSelected =
      selectedSymbolId !== null &&
      (edge.from === selectedSymbolId || edge.to === selectedSymbolId);

    const isBothCompiled = itemById.has(edge.from) && itemById.has(edge.to);
    const opacity =
      selectedSymbolId !== null
        ? touchesSelected
          ? 1
          : 0.22
        : isBothCompiled
        ? 0.85
        : 0.38;

    flowEdges.push({
      id: dedupKey,
      source: edge.from,
      target: edge.to,
      type: "smoothstep",
      animated: cfg.animated && (selectedSymbolId === null || touchesSelected),
      style: {
        stroke: cfg.color,
        strokeWidth: touchesSelected ? cfg.width + 0.9 : cfg.width,
        strokeDasharray: cfg.strokeDasharray,
        opacity,
      },
      markerEnd: {
        type: MarkerType.ArrowClosed,
        color: cfg.color,
        width: 14,
        height: 14,
      },
    });
  }

  return {
    nodes: laidOutNodes,
    edges: flowEdges,
    hiddenCount: unselectedAll.length,
  };
}

function AstGraphInner({
  compile,
  graph,
  selectedSymbolId,
  onSelectSymbol,
}: AstGraphViewProps) {
  const [showUnselected, setShowUnselected] = useState(false);
  const { fitView } = useReactFlow();

  const { nodes, edges, hiddenCount } = useMemo(
    () => buildFlowElements(compile, graph, selectedSymbolId, showUnselected),
    [compile, graph, selectedSymbolId, showUnselected]
  );

  // Core nodes = all Tier 1 + top Tier 2 symbols (up to 10 total) for crisp readable default focus
  const coreNodes = useMemo(() => {
    const t1 = nodes.filter((n) => n.data.tier === 1);
    const t2 = nodes.filter((n) => n.data.tier === 2);
    const remainingSlots = Math.max(2, 10 - t1.length);
    const combined = [...t1, ...t2.slice(0, remainingSlots)];
    return combined.length > 0 ? combined : nodes.slice(0, 8);
  }, [nodes]);

  const handleFocusCore = () => {
    if (coreNodes.length > 0) {
      fitView({ nodes: coreNodes, padding: 0.25, maxZoom: 1.0, duration: 350 });
    } else {
      fitView({ padding: 0.18, maxZoom: 1.0, duration: 350 });
    }
  };

  const handleFitAll = () => {
    fitView({ padding: 0.15, maxZoom: 1.0, duration: 350 });
  };

  // Re-fit graph smoothly when compiled dataset or unselected toggle changes
  useEffect(() => {
    const t = window.setTimeout(() => {
      if (nodes.length > 18 && coreNodes.length > 0) {
        fitView({ nodes: coreNodes, padding: 0.25, maxZoom: 1.0, duration: 350 });
      } else {
        fitView({ padding: 0.18, maxZoom: 1.0, duration: 350 });
      }
    }, 50);
    return () => window.clearTimeout(t);
  }, [
    compile.task,
    compile.usedTokens,
    compile.items.length,
    showUnselected,
    nodes.length,
    coreNodes,
    fitView,
  ]);

  return (
    <div className="relative h-full w-full bg-[#09090b] console-grid-bg overflow-hidden">
      {/* Top-Left Graph Header & Controls */}
      <div className="pointer-events-none absolute top-3 left-3 right-3 z-10 flex flex-wrap items-center justify-between gap-2">
        <div className="pointer-events-auto flex items-center gap-2 rounded-lg border border-white/10 bg-[#0d0d11]/90 px-3 py-1.5 backdrop-blur-md">
          <Network className="w-3.5 h-3.5 text-emerald-400" />
          <span className="text-xs font-semibold tracking-wide text-zinc-200">
            AST Dependency Graph
          </span>
          <span className="h-3 w-px bg-white/10" />
          <div className="flex items-center gap-1.5 font-mono text-[11px]">
            <span className="rounded bg-emerald-500/15 px-1.5 py-0.5 text-emerald-300 border border-emerald-500/30">
              T1 {compile.metrics.tier1Count}
            </span>
            <span className="rounded bg-amber-500/15 px-1.5 py-0.5 text-amber-300 border border-amber-500/30">
              T2 {compile.metrics.tier2Count}
            </span>
            <span className="rounded bg-sky-500/15 px-1.5 py-0.5 text-sky-300 border border-sky-500/30">
              T3 {compile.metrics.tier3Count}
            </span>
          </div>
        </div>

        <div className="pointer-events-auto flex items-center gap-2">
          <button
            type="button"
            onClick={() => setShowUnselected((v) => !v)}
            className={`flex items-center gap-1.5 rounded-lg border px-2.5 py-1.5 text-xs font-medium backdrop-blur-md transition cursor-pointer ${
              showUnselected
                ? "border-zinc-500/70 bg-zinc-800/90 text-zinc-100"
                : "border-white/10 bg-[#0d0d11]/90 text-zinc-400 hover:text-zinc-200 hover:border-white/20"
            }`}
            title="Toggle pruned context symbols not selected for the current budget"
          >
            {showUnselected ? (
              <Eye className="w-3.5 h-3.5 text-zinc-200" />
            ) : (
              <EyeOff className="w-3.5 h-3.5 text-zinc-500" />
            )}
            <span>Pruned Nodes ({hiddenCount})</span>
          </button>

          <button
            type="button"
            onClick={handleFocusCore}
            className="flex items-center gap-1.5 rounded-lg border border-emerald-500/35 bg-emerald-500/12 px-2.5 py-1.5 text-xs font-medium text-emerald-200 backdrop-blur-md hover:bg-emerald-500/20 hover:border-emerald-400/55 transition cursor-pointer"
            title="Zoom directly onto Tier 1 & top Tier 2 core symbols for readable labels"
          >
            <Crosshair className="w-3.5 h-3.5 text-emerald-400" />
            <span>Focus Core</span>
          </button>

          <button
            type="button"
            onClick={handleFitAll}
            className="flex items-center gap-1.5 rounded-lg border border-white/10 bg-[#0d0d11]/90 px-2.5 py-1.5 text-xs font-medium text-zinc-300 backdrop-blur-md hover:border-white/20 hover:text-white transition cursor-pointer"
            title="Fit entire AST dependency graph to canvas"
          >
            <Maximize2 className="w-3.5 h-3.5" />
            <span>Fit All</span>
          </button>
        </div>
      </div>

      <ReactFlow
        nodes={nodes}
        edges={edges}
        nodeTypes={nodeTypes}
        onNodeClick={(_, node) => onSelectSymbol(node.id)}
        fitView
        fitViewOptions={{ padding: 0.16 }}
        minZoom={0.25}
        maxZoom={1.75}
        proOptions={{ hideAttribution: true }}
        nodesDraggable
        nodesConnectable={false}
        elementsSelectable
      >
        <Background
          variant={BackgroundVariant.Dots}
          gap={22}
          size={1}
          color="rgba(255,255,255,0.08)"
        />
        <Controls position="bottom-right" showInteractive={false} />
        <MiniMap
          position="top-right"
          style={{ marginTop: 48, width: 156, height: 100 }}
          pannable
          zoomable
          bgColor="#0c0c11"
          maskColor="rgba(9, 9, 11, 0.55)"
          maskStrokeColor="rgba(16, 185, 129, 0.55)"
          maskStrokeWidth={1.5}
          nodeStrokeWidth={2}
          nodeColor={(n) => {
            const tier = (n.data as { tier?: ResolutionTier | null })?.tier;
            if (tier === 1) return "#10b981";
            if (tier === 2) return "#f59e0b";
            if (tier === 3) return "#38bdf8";
            return "#52525b";
          }}
          nodeStrokeColor={(n) => {
            const tier = (n.data as { tier?: ResolutionTier | null })?.tier;
            if (tier === 1) return "#34d399";
            if (tier === 2) return "#fbbf24";
            if (tier === 3) return "#7dd3fc";
            return "#71717a";
          }}
        />
      </ReactFlow>

      {/* Bottom-Left Edge Legend */}
      <div className="pointer-events-none absolute bottom-3 left-3 z-10 flex flex-wrap items-center gap-3 rounded-lg border border-white/10 bg-[#0d0d11]/90 px-3 py-1.5 text-[11px] text-zinc-400 backdrop-blur-md">
        <span className="font-mono text-[10px] uppercase tracking-wider text-zinc-500">
          Edges
        </span>
        <div className="flex items-center gap-1.5">
          <span className="h-[2px] w-4 bg-emerald-400 inline-block" />
          <span className="text-zinc-300">calls</span>
        </div>
        <div className="flex items-center gap-1.5">
          <span className="h-0 w-4 border-t-2 border-dashed border-sky-400 inline-block" />
          <span className="text-zinc-300">references_type</span>
        </div>
        <div className="flex items-center gap-1.5">
          <span className="h-[2px] w-4 bg-zinc-500 inline-block" />
          <span className="text-zinc-300">imports</span>
        </div>
        <div className="flex items-center gap-1.5">
          <span className="h-0 w-4 border-t-2 border-dotted border-purple-400 inline-block" />
          <span className="text-zinc-300">git_cochange</span>
        </div>
      </div>
    </div>
  );
}

export function AstGraphView(props: AstGraphViewProps) {
  return (
    <ReactFlowProvider>
      <AstGraphInner {...props} />
    </ReactFlowProvider>
  );
}
