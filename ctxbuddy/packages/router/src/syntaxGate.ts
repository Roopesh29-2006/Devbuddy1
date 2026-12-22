import { createRequire } from "node:module";
import path from "node:path";
import Parser from "web-tree-sitter";
import { GRAMMAR_FILES, type SupportedLanguage } from "@ctx-compile/compiler";
import type { SyntaxErrorDetail, VerificationResult } from "./types.js";

const require = createRequire(import.meta.url);

type SyntaxNode = Parser.SyntaxNode;

const FENCE_LANG_MAP: Record<string, SupportedLanguage> = {
  ts: "typescript",
  typescript: "typescript",
  mts: "typescript",
  cts: "typescript",
  tsx: "tsx",
  js: "javascript",
  javascript: "javascript",
  jsx: "javascript",
  mjs: "javascript",
  cjs: "javascript",
  py: "python",
  python: "python",
  java: "java",
  go: "go",
  golang: "go",
  rs: "rust",
  rust: "rust",
  cs: "csharp",
  csharp: "csharp",
  "c#": "csharp",
  rb: "ruby",
  ruby: "ruby",
  swift: "swift",
  c: "c",
  h: "cpp",
  cpp: "cpp",
  cc: "cpp",
  "c++": "cpp",
};

const NON_CODE_FENCE_LANGS = new Set([
  "text",
  "txt",
  "md",
  "markdown",
  "bash",
  "sh",
  "shell",
  "zsh",
  "powershell",
  "ps1",
  "yaml",
  "yml",
  "toml",
  "ini",
  "diff",
  "patch",
  "sql",
  "html",
  "css",
  "scss",
  "xml",
  "mermaid",
  "plaintext",
]);

const REFUSAL_PATTERNS = [
  /^\s*(?:i'?m sorry|i apologize|i cannot|i can't|as an ai\b|i am unable to|cannot fulfill this request)/i,
  /\b(?:unable to complete this request|cannot provide (?:the|a) (?:solution|code|implementation))\b/i,
];

let sharedInitPromise: Promise<void> | null = null;
const sharedLanguages = new Map<SupportedLanguage, Parser.Language>();

async function ensureTreeSitterInit(): Promise<void> {
  if (!sharedInitPromise) {
    sharedInitPromise = Parser.init();
  }
  await sharedInitPromise;
}

async function loadGrammar(lang: SupportedLanguage): Promise<Parser.Language> {
  await ensureTreeSitterInit();
  const cached = sharedLanguages.get(lang);
  if (cached) return cached;

  const wasmsPkgDir = path.dirname(
    require.resolve("tree-sitter-wasms/package.json")
  );
  const wasmPath = path.join(wasmsPkgDir, "out", GRAMMAR_FILES[lang]);
  const loaded = await Parser.Language.load(wasmPath);
  sharedLanguages.set(lang, loaded);
  return loaded;
}

interface ExtractedBlock {
  index: number;
  rawLang: string;
  language: SupportedLanguage | "json" | null;
  code: string;
}

function guessLanguage(
  code: string,
  defaultLanguage?: SupportedLanguage
): SupportedLanguage | null {
  if (defaultLanguage) return defaultLanguage;
  const trimmed = code.trim();
  if (!trimmed) return null;
  if (/^\s*(?:def |class \w+\s*\(|from \w+ import |import \w+\s*$)/m.test(trimmed)) {
    return "python";
  }
  if (
    /\b(?:interface |type \w+\s*=|export (?:async )?function|:\s*(?:string|number|boolean|Promise<|Record<|void))\b/.test(
      trimmed
    )
  ) {
    return "typescript";
  }
  if (/\b(?:function |const |let |var |=>|export |import )\b/.test(trimmed)) {
    return "javascript";
  }
  return null;
}

function extractFencedBlocks(
  text: string,
  defaultLanguage?: SupportedLanguage
): { blocks: ExtractedBlock[]; hasUnclosedFence: boolean; trailingUnclosed?: ExtractedBlock } {
  const blocks: ExtractedBlock[] = [];
  const fenceRegex = /```([a-zA-Z0-9_+#-]*)[ \t]*\r?\n([\s\S]*?)```/g;
  let match: RegExpExecArray | null;
  let lastMatchEnd = 0;

  while ((match = fenceRegex.exec(text)) !== null) {
    const rawLang = (match[1] ?? "").trim().toLowerCase();
    const code = match[2] ?? "";
    lastMatchEnd = fenceRegex.lastIndex;

    let language: SupportedLanguage | "json" | null = null;
    if (rawLang === "json" || rawLang === "jsonc") {
      language = "json";
    } else if (rawLang && FENCE_LANG_MAP[rawLang]) {
      language = FENCE_LANG_MAP[rawLang];
    } else if (!rawLang) {
      language = guessLanguage(code, defaultLanguage);
    } else if (!NON_CODE_FENCE_LANGS.has(rawLang)) {
      language = null;
    }

    blocks.push({
      index: blocks.length + 1,
      rawLang: rawLang || (language ?? "unknown"),
      language,
      code,
    });
  }

  // Check if there's an unclosed ``` fence after the last closed block
  const remainder = text.slice(lastMatchEnd);
  const openFenceMatch = /```([a-zA-Z0-9_+#-]*)[ \t]*\r?\n([\s\S]*)$/.exec(
    remainder
  );
  if (openFenceMatch) {
    const rawLang = (openFenceMatch[1] ?? "").trim().toLowerCase();
    const code = openFenceMatch[2] ?? "";
    const language =
      rawLang === "json"
        ? "json"
        : rawLang && FENCE_LANG_MAP[rawLang]
          ? FENCE_LANG_MAP[rawLang]
          : !rawLang
            ? guessLanguage(code, defaultLanguage)
            : null;
    return {
      blocks,
      hasUnclosedFence: true,
      trailingUnclosed: {
        index: blocks.length + 1,
        rawLang: rawLang || (language ?? "unknown"),
        language,
        code,
      },
    };
  }

  return { blocks, hasUnclosedFence: false };
}

function collectTreeSitterErrors(
  root: SyntaxNode,
  code: string,
  blockIndex: number,
  language: SupportedLanguage
): SyntaxErrorDetail[] {
  const details: SyntaxErrorDetail[] = [];
  const lines = code.split(/\r?\n/);
  const seenKeys = new Set<string>();

  function walk(node: SyntaxNode): void {
    if (details.length >= 5) return;

    if (node.isMissing) {
      const line = node.startPosition.row + 1;
      const column = node.startPosition.column + 1;
      const key = `missing:${line}:${column}:${node.type}`;
      if (!seenKeys.has(key)) {
        seenKeys.add(key);
        const snippet = (lines[line - 1] ?? "").trim().slice(0, 80);
        details.push({
          blockIndex,
          language,
          line,
          column,
          message: `Missing expected token "${node.type}"`,
          snippet,
        });
      }
      return;
    }

    if (node.type === "ERROR") {
      const line = node.startPosition.row + 1;
      const column = node.startPosition.column + 1;
      const key = `error:${line}:${column}`;
      if (!seenKeys.has(key)) {
        seenKeys.add(key);
        const snippet =
          node.text.split(/\r?\n/)[0]?.trim().slice(0, 80) ||
          (lines[line - 1] ?? "").trim().slice(0, 80);
        details.push({
          blockIndex,
          language,
          line,
          column,
          message: `Syntax error near "${snippet || "<unexpected token>"}"`,
          snippet,
        });
      }
      return;
    }

    if (node.hasError) {
      for (const child of node.children) {
        if (child.hasError || child.isMissing || child.type === "ERROR") {
          walk(child);
        }
      }
    }
  }

  walk(root);

  if (details.length === 0 && root.hasError) {
    details.push({
      blockIndex,
      language,
      line: 1,
      column: 1,
      message: `Tree-sitter reported a syntax error in ${language} block`,
      snippet: (lines[0] ?? "").trim().slice(0, 80),
    });
  }

  return details;
}

function checkDelimiterBalance(code: string): string | null {
  const stack: Array<{ ch: string; line: number }> = [];
  const pairs: Record<string, string> = { "(": ")", "{": "}", "[": "]" };
  const closers = new Set([")", "}", "]"]);

  let inSingle = false;
  let inDouble = false;
  let inTemplate = false;
  let inLineComment = false;
  let inBlockComment = false;
  let line = 1;

  for (let i = 0; i < code.length; i++) {
    const ch = code[i];
    const next = code[i + 1];

    if (ch === "\n") {
      line++;
      inLineComment = false;
      continue;
    }

    if (inLineComment) continue;
    if (inBlockComment) {
      if (ch === "*" && next === "/") {
        inBlockComment = false;
        i++;
      }
      continue;
    }

    if (inSingle) {
      if (ch === "\\") {
        i++;
      } else if (ch === "'") {
        inSingle = false;
      }
      continue;
    }
    if (inDouble) {
      if (ch === "\\") {
        i++;
      } else if (ch === '"') {
        inDouble = false;
      }
      continue;
    }
    if (inTemplate) {
      if (ch === "\\") {
        i++;
      } else if (ch === "`") {
        inTemplate = false;
      }
      continue;
    }

    if (ch === "/" && next === "/") {
      inLineComment = true;
      i++;
      continue;
    }
    if (ch === "/" && next === "*") {
      inBlockComment = true;
      i++;
      continue;
    }
    if (ch === "'") {
      inSingle = true;
      continue;
    }
    if (ch === '"') {
      inDouble = true;
      continue;
    }
    if (ch === "`") {
      inTemplate = true;
      continue;
    }

    if (pairs[ch]) {
      stack.push({ ch, line });
    } else if (closers.has(ch)) {
      const top = stack.pop();
      if (!top || pairs[top.ch] !== ch) {
        return `Unmatched closing delimiter "${ch}" on line ${line}`;
      }
    }
  }

  if (stack.length > 0) {
    const unclosed = stack[stack.length - 1];
    return `Unclosed delimiter "${unclosed.ch}" opened on line ${unclosed.line} (missing "${pairs[unclosed.ch]}")`;
  }
  return null;
}

export class SyntaxGate {
  private parser: Parser | null = null;

  private async getParser(): Promise<Parser> {
    await ensureTreeSitterInit();
    if (!this.parser) {
      this.parser = new Parser();
    }
    return this.parser;
  }

  private async verifyCodeBlock(
    block: ExtractedBlock
  ): Promise<{ errors: string[]; details: SyntaxErrorDetail[]; checked: boolean }> {
    const errors: string[] = [];
    const details: SyntaxErrorDetail[] = [];

    if (!block.language) {
      return { errors, details, checked: false };
    }

    if (block.language === "json") {
      try {
        JSON.parse(block.code);
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        errors.push(`Block #${block.index} (json): Invalid JSON - ${msg}`);
        details.push({
          blockIndex: block.index,
          language: "json",
          line: 1,
          column: 1,
          message: msg,
          snippet: block.code.trim().slice(0, 80),
        });
      }
      return { errors, details, checked: true };
    }

    const grammar = await loadGrammar(block.language);
    const parser = await this.getParser();
    parser.setLanguage(grammar);
    const tree = parser.parse(block.code);

    try {
      if (tree.rootNode.hasError) {
        const found = collectTreeSitterErrors(
          tree.rootNode,
          block.code,
          block.index,
          block.language
        );
        for (const d of found) {
          details.push(d);
          errors.push(
            `Block #${d.blockIndex} (${d.language}) line ${d.line}, col ${d.column}: ${d.message}`
          );
        }
      }
    } finally {
      tree.delete();
    }

    if (
      errors.length === 0 &&
      /^(?:typescript|tsx|javascript|java)$/.test(block.language)
    ) {
      const delimiterErr = checkDelimiterBalance(block.code);
      if (delimiterErr) {
        errors.push(`Block #${block.index} (${block.language}): ${delimiterErr}`);
      }
    }

    return { errors, details, checked: true };
  }

  async verify(
    output: string,
    defaultLanguage?: SupportedLanguage
  ): Promise<VerificationResult> {
    const trimmed = output?.trim() ?? "";
    if (trimmed.length < 5) {
      return {
        passed: false,
        errors: ["Model returned empty or trivially short output"],
        checkedBlocks: 0,
        confidence: 0,
        details: [],
      };
    }

    const errors: string[] = [];
    const details: SyntaxErrorDetail[] = [];
    let checkedBlocks = 0;

    const { blocks, hasUnclosedFence, trailingUnclosed } = extractFencedBlocks(
      output,
      defaultLanguage
    );

    if (hasUnclosedFence) {
      errors.push(
        "Unclosed fenced code block detected (missing closing ``` delimiter)"
      );
      if (trailingUnclosed && trailingUnclosed.code.trim().length > 0) {
        const res = await this.verifyCodeBlock(trailingUnclosed);
        if (res.checked) checkedBlocks++;
        errors.push(...res.errors);
        details.push(...res.details);
      }
    }

    for (const block of blocks) {
      if (!block.code.trim()) continue;
      const res = await this.verifyCodeBlock(block);
      if (res.checked) {
        checkedBlocks++;
      }
      errors.push(...res.errors);
      details.push(...res.details);
    }

    // If no fenced blocks exist, check for refusal or raw unfenced code
    if (blocks.length === 0 && !hasUnclosedFence) {
      const isRefusal = REFUSAL_PATTERNS.some((p) => p.test(trimmed));
      if (isRefusal) {
        errors.push(
          "Model output appears to be a refusal or inability statement without code"
        );
      } else {
        const looksLikeRawCode =
          /^(?:export\s+|import\s+|function\s+|async\s+function\s+|class\s+|interface\s+|type\s+|const\s+|def\s+)/m.test(
            trimmed
          );
        if (looksLikeRawCode) {
          const guessed = guessLanguage(trimmed, defaultLanguage);
          if (guessed) {
            const res = await this.verifyCodeBlock({
              index: 1,
              rawLang: guessed,
              language: guessed,
              code: trimmed,
            });
            if (res.checked) checkedBlocks++;
            errors.push(...res.errors);
            details.push(...res.details);
          }
        }
      }
    }

    const passed = errors.length === 0;
    const confidence = passed
      ? checkedBlocks > 0
        ? 0.98
        : 0.85
      : Number(Math.max(0.05, 0.42 - errors.length * 0.12).toFixed(2));

    return {
      passed,
      errors,
      checkedBlocks,
      confidence,
      details,
    };
  }
}

const defaultGate = new SyntaxGate();

export async function verifyResponseSyntax(
  output: string,
  defaultLanguage?: SupportedLanguage
): Promise<VerificationResult> {
  return defaultGate.verify(output, defaultLanguage);
}
