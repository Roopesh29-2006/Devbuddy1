import {
  formatOtherPlaces,
  itemHeader,
  type CompiledItem,
  type CompileResult,
} from "@ctx-compile/compiler";

/** A token of code is about four characters, so a packet within its budget is not cut. */
const CHARS_PER_TOKEN = 4.5;

export function defaultMaxChars(tokenBudget = 4000): number {
  return Math.min(40_000, Math.round(tokenBudget * CHARS_PER_TOKEN));
}

function formatItemBlock(item: CompiledItem): string {
  return `${itemHeader(item)}\n${item.content}`;
}

function buildOmittedFooter(
  keptCount: number,
  totalCount: number,
  maxChars: number,
  omittedIds: string[]
): string {
  const idList = omittedIds.join(", ");
  return [
    `// [INLINE CAP: kept ${keptCount}/${totalCount} symbols within ${maxChars} chars to avoid disk spooling]`,
    `// Omitted symbolIds (batch-expand via expand_symbols): ${idList}`,
  ].join("\n");
}

/**
 * Caps a compiled context packet to `maxChars` at clean symbol boundaries so
 * MCP clients keep the packet inline instead of spooling to a temporary file.
 */
export function capFormattedPacket(
  result: CompileResult,
  maxChars = defaultMaxChars(result.tokenBudget)
): string {
  if (result.formattedPacket.length <= maxChars || result.items.length === 0) {
    return result.formattedPacket;
  }

  const firstBlockIdx = result.formattedPacket.indexOf("\n// [");
  const header =
    firstBlockIdx !== -1
      ? result.formattedPacket.slice(0, firstBlockIdx).trimEnd()
      : [
          "# Compiled Context Packet",
          `- Task: ${result.task}`,
          `- Budget: ${result.usedTokens} / ${result.tokenBudget} tokens (raw baseline: ${result.rawBaselineTokens} tokens, saved ${result.savingsPercent}%)`,
        ].join("\n");

  const blocks = result.items.map(formatItemBlock);
  const places = formatOtherPlaces(result.otherPlaces ?? []).trim();
  let kept = new Set<number>();
  const render = (indexes: Set<number>): string => {
    const omittedIds = result.items.filter((_, i) => !indexes.has(i)).map((item) => item.symbolId);
    const parts = [header, ...blocks.filter((_, i) => indexes.has(i))];
    if (omittedIds.length > 0) {
      parts.push(buildOmittedFooter(indexes.size, result.items.length, maxChars, omittedIds));
    }
    if (places) parts.push(places);
    return parts.join("\n\n");
  };

  // A piece that is too long is left out on its own; shorter ones after it still go in.
  for (let i = 0; i < blocks.length; i++) {
    const next = new Set(kept).add(i);
    if (render(next).length <= maxChars) kept = next;
    else if (i === 0) break;
  }

  // Always retain at least the top-ranked symbol (clipped cleanly if oversized)
  if (kept.size === 0) {
    const omittedIds = result.items.slice(1).map((item) => item.symbolId);
    const footer =
      omittedIds.length > 0
        ? buildOmittedFooter(1, result.items.length, maxChars, omittedIds)
        : "";
    const overhead =
      header.length + 2 + (footer ? footer.length + 2 : 0) + 24;
    const available = Math.max(120, maxChars - overhead);
    const clippedFirst =
      blocks[0].length > available
        ? `${blocks[0].slice(0, available).trimEnd()}\n// ... (use expand_symbols)`
        : blocks[0];
    return footer
      ? [header, clippedFirst, footer].join("\n\n")
      : [header, clippedFirst].join("\n\n");
  }

  return render(kept);
}
