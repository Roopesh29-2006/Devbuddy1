import type { SupportedLanguage } from "@ctx-compile/compiler";
import type { SyntaxGate } from "./syntaxGate.js";

export interface ShadowParityScore {
  astParity: number;
  structuralParity: number;
  overallParity: number;
  passedThreshold: boolean;
  fastSyntaxPassed: boolean;
  frontierSyntaxPassed: boolean;
  notes: string;
}

const CODE_STOP_WORDS = new Set([
  "const",
  "let",
  "var",
  "function",
  "return",
  "export",
  "import",
  "from",
  "default",
  "class",
  "interface",
  "type",
  "enum",
  "async",
  "await",
  "public",
  "private",
  "protected",
  "readonly",
  "string",
  "number",
  "boolean",
  "void",
  "any",
  "unknown",
  "null",
  "undefined",
  "true",
  "false",
  "this",
  "self",
  "def",
  "none",
  "pass",
  "else",
  "elif",
  "try",
  "catch",
  "throw",
  "new",
  "for",
  "while",
  "switch",
  "case",
  "break",
  "continue",
  "simulated",
  "tier",
  "fast",
  "frontier",
  "model",
]);

function extractCodeText(output: string): { code: string; blockCount: number } {
  const blocks: string[] = [];
  const regex = /```[a-zA-Z0-9_+-]*[ \t]*\r?\n([\s\S]*?)```/g;
  let match: RegExpExecArray | null;
  while ((match = regex.exec(output)) !== null) {
    if (match[1]?.trim()) {
      blocks.push(match[1]);
    }
  }
  return {
    code: blocks.length > 0 ? blocks.join("\n") : output,
    blockCount: blocks.length,
  };
}

function extractSemanticTokens(text: string): Set<string> {
  const tokens = new Set<string>();
  const rawIdentifiers = text.match(/[a-zA-Z_][a-zA-Z0-9_]*/g) ?? [];

  for (const ident of rawIdentifiers) {
    const lowerFull = ident.toLowerCase();
    if (lowerFull.length >= 3 && !CODE_STOP_WORDS.has(lowerFull)) {
      tokens.add(lowerFull);
    }

    // Split camelCase and snake_case so equivalent helper names share domain subtokens
    const parts = ident
      .replace(/([a-z0-9])([A-Z])/g, "$1 $2")
      .toLowerCase()
      .split(/[^a-z0-9]+/)
      .filter((p) => p.length >= 3 && !CODE_STOP_WORDS.has(p));

    for (const part of parts) {
      tokens.add(part);
    }
  }

  return tokens;
}

function extractDeclaredSymbols(code: string): Set<string> {
  const declared = new Set<string>();
  const patterns = [
    /\b(?:export\s+)?(?:async\s+)?function\s+([a-zA-Z_][a-zA-Z0-9_]*)/g,
    /\b(?:export\s+)?(?:class|interface|type|enum)\s+([a-zA-Z_][a-zA-Z0-9_]*)/g,
    /\bdef\s+([a-zA-Z_][a-zA-Z0-9_]*)/g,
  ];

  for (const pattern of patterns) {
    let m: RegExpExecArray | null;
    while ((m = pattern.exec(code)) !== null) {
      if (m[1]) {
        const subparts = m[1]
          .replace(/([a-z0-9])([A-Z])/g, "$1 $2")
          .toLowerCase()
          .split(/[^a-z0-9]+/)
          .filter((p) => p.length >= 3 && !CODE_STOP_WORDS.has(p));
        for (const p of subparts) {
          declared.add(p);
        }
      }
    }
  }

  return declared;
}

function computeF1(a: Set<string>, b: Set<string>): number {
  if (a.size === 0 && b.size === 0) return 1;
  if (a.size === 0 || b.size === 0) return 0;

  let intersection = 0;
  for (const item of a) {
    if (b.has(item)) intersection++;
  }
  return (2 * intersection) / (a.size + b.size);
}

function computeShapeScore(
  fastCode: string,
  fastBlocks: number,
  frontierCode: string,
  frontierBlocks: number
): number {
  const features = [
    fastBlocks > 0 === frontierBlocks > 0,
    /\b(?:export\s+|def\s+|function\s+|class\s+)/.test(fastCode) ===
      /\b(?:export\s+|def\s+|function\s+|class\s+)/.test(frontierCode),
    /\breturn\b/.test(fastCode) === /\breturn\b/.test(frontierCode),
    /(?::\s*[A-Z]?[a-zA-Z0-9_<>\[\]| ]+|->\s*[a-zA-Z0-9_\[\], ]+)/.test(
      fastCode
    ) ===
      /(?::\s*[A-Z]?[a-zA-Z0-9_<>\[\]| ]+|->\s*[a-zA-Z0-9_\[\], ]+)/.test(
        frontierCode
      ),
  ];

  const matched = features.filter(Boolean).length / features.length;
  const fastLen = Math.max(1, fastCode.trim().length);
  const frontierLen = Math.max(1, frontierCode.trim().length);
  const lenRatio = Math.min(fastLen, frontierLen) / Math.max(fastLen, frontierLen);
  const completeness = Math.min(1, 0.35 + 0.65 * Math.sqrt(lenRatio));

  return 0.6 * matched + 0.4 * completeness;
}

export async function scoreShadowParity(
  fastOutput: string,
  frontierOutput: string,
  language: SupportedLanguage,
  syntaxGate: SyntaxGate,
  threshold = 0.9
): Promise<ShadowParityScore> {
  const [fastGate, frontierGate] = await Promise.all([
    syntaxGate.verify(fastOutput, language),
    syntaxGate.verify(frontierOutput, language),
  ]);

  // 1. AST Parity (0..1)
  let astParity: number;
  if (fastGate.passed) {
    if (fastGate.checkedBlocks > 0) {
      astParity = 1.0;
    } else if (frontierGate.checkedBlocks > 0) {
      astParity = 0.65;
    } else {
      astParity = 0.95;
    }
  } else {
    const onlyMinorFenceWarning =
      (fastGate.details?.length ?? 0) === 0 &&
      fastGate.errors.length === 1 &&
      /unclosed/i.test(fastGate.errors[0]);
    astParity = onlyMinorFenceWarning ? 0.5 : 0.0;
  }

  // 2. Structural Parity (0..1)
  const fastExtracted = extractCodeText(fastOutput);
  const frontierExtracted = extractCodeText(frontierOutput);

  const fastTokens = extractSemanticTokens(fastExtracted.code);
  const frontierTokens = extractSemanticTokens(frontierExtracted.code);
  const tokenF1 = computeF1(fastTokens, frontierTokens);

  const fastDeclared = extractDeclaredSymbols(fastExtracted.code);
  const frontierDeclared = extractDeclaredSymbols(frontierExtracted.code);
  const declF1 =
    fastDeclared.size > 0 && frontierDeclared.size > 0
      ? computeF1(fastDeclared, frontierDeclared)
      : tokenF1;

  const shapeScore = computeShapeScore(
    fastExtracted.code,
    fastExtracted.blockCount,
    frontierExtracted.code,
    frontierExtracted.blockCount
  );

  let rawStructural = 0.45 * tokenF1 + 0.25 * declF1 + 0.3 * shapeScore;
  if (!fastGate.passed) {
    rawStructural *= 0.55;
  }
  const structuralParity = Number(
    Math.min(0.99, Math.max(0, rawStructural)).toFixed(3)
  );

  // 3. Weighted Overall Parity
  const overallParity = Number(
    (0.55 * astParity + 0.45 * structuralParity).toFixed(3)
  );
  const passedThreshold = overallParity >= threshold;

  const notes = fastGate.passed
    ? `AST verified (${fastGate.checkedBlocks} block${fastGate.checkedBlocks === 1 ? "" : "s"}); ${(structuralParity * 100).toFixed(1)}% structural & symbol parity vs Frontier`
    : `Fast-tier AST check failed (${fastGate.errors.length} error${fastGate.errors.length === 1 ? "" : "s"}): ${fastGate.errors[0]}`;

  return {
    astParity,
    structuralParity,
    overallParity,
    passedThreshold,
    fastSyntaxPassed: fastGate.passed,
    frontierSyntaxPassed: frontierGate.passed,
    notes,
  };
}
