import {
  itemHeader,
  type CompiledItem,
  type CompileResult,
} from "@ctx-compile/compiler";

export const DEFAULT_INLINE_MAX_CHARS = 7200;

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
  maxChars = DEFAULT_INLINE_MAX_CHARS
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
  const keptBlocks: string[] = [];

  for (let i = 0; i < blocks.length; i++) {
    const omittedIds = result.items.slice(i + 1).map((item) => item.symbolId);
    const footer =
      omittedIds.length > 0
        ? buildOmittedFooter(i + 1, result.items.length, maxChars, omittedIds)
        : "";
    const candidateParts = [header, ...keptBlocks, blocks[i]];
    if (footer) candidateParts.push(footer);
    const candidate = candidateParts.join("\n\n");

    if (candidate.length <= maxChars) {
      keptBlocks.push(blocks[i]);
    } else {
      break;
    }
  }

  // Always retain at least the top-ranked symbol (clipped cleanly if oversized)
  if (keptBlocks.length === 0) {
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

  const omittedIds = result.items
    .slice(keptBlocks.length)
    .map((item) => item.symbolId);

  if (omittedIds.length === 0) {
    return [header, ...keptBlocks].join("\n\n");
  }

  const footer = buildOmittedFooter(
    keptBlocks.length,
    result.items.length,
    maxChars,
    omittedIds
  );
  return [header, ...keptBlocks, footer].join("\n\n");
}
