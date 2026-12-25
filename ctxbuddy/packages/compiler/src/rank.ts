/**
 * Decides which code a request is about. Four signals, each between 0 and 1:
 *  - words:   the request's words in a function's name, comment and code; rare words count more
 *  - file:    the same for the whole file, so a function in the right file is ahead of a look-alike
 *  - links:   what the matching functions call, or are called by
 *  - history: files that earlier commits with a similar message changed
 */
import type { PastCommit } from "./gitGraph.js";
import type { CodeGraph } from "./graph.js";
import type { SymbolNode } from "./types.js";

/** Found on the first half of 102 real commits and checked on the other half. */
export const WEIGHTS = { words: 1, file: 1, links: 0.5, history: 0.5 };

const FIELD = { name: 3, owner: 1.5, fileName: 1.5, folder: 0.4, doc: 1.2, body: 1 };
const K1 = 1.2;
const B = 0.6;
/** Above 1, one rare word beats several common ones, so a long description does not lead to whatever is long. */
const RARITY = 2;

/** Words that say what to do or hold a sentence together, not what the code is about. */
const STOP = new Set(
  (
    "a an the and or but if then else for with without that this these those from into onto of on in at to by as is are was were be been being it its " +
    "i we you they he she them our your my me us do does did done dont don doesn t s can could should would will may might must shall have has had not no nor only also just " +
    "when where why how what which who whose while than so such too very more most much many some any all each every both either new now please want need " +
    "add adds added fix fixes fixed update updates updated create creates created make makes made use uses used using change changes changed implement implements " +
    "implemented remove removes removed support supports supported improve improves improved let lets get gets got go goes give show tell find look check allow ensure " +
    "say says said saying still already yet again although though soon always never sometimes often ever really actually clearly same other another because since until " +
    "instead well even here there come comes came keep keeps take takes took put puts try tries tried wants wanted cause causes caused problem problems issue issues " +
    "bug bugs wrong wrongly right correct correctly properly thing things way ways like " +
    "src lib main java js ts tsx jsx py com org www http https"
  ).split(" ")
);

const stems = new Map<string, string>();

/** `orders` and `order`, `caching` and `cached` are the same word. */
function stem(word: string): string {
  let s = stems.get(word);
  if (s !== undefined) return s;
  s = word;
  if (s.length > 4 && s.endsWith("ies")) s = `${s.slice(0, -3)}y`;
  else if (s.length > 4 && /(?:s|x|z|ch|sh)es$/.test(s)) s = s.slice(0, -2);
  else if (s.length > 3 && s.endsWith("s") && !/(?:ss|us|is)$/.test(s)) s = s.slice(0, -1);
  if (s.length > 5 && s.endsWith("ing")) s = s.slice(0, -3);
  else if (s.length > 4 && s.endsWith("ed") && !s.endsWith("eed")) s = s.slice(0, -2);
  if (s.length > 4 && s.endsWith("e")) s = s.slice(0, -1);
  if (s.length > 4 && /([bdfgmnprt])\1$/.test(s)) s = s.slice(0, -1);
  if (stems.size < 200_000) stems.set(word, s);
  return s;
}

const WORD = /[A-Za-z][a-z]+|[A-Z]+(?![a-z])|[a-z]+|\d+/g;

/** Whole words of names and text: `findItemsByOrder` is find, item, by, order. */
export function wordsOf(text: string): string[] {
  const out: string[] = [];
  for (const part of text.match(WORD) ?? []) {
    if (part.length > 1) out.push(stem(part.toLowerCase()));
  }
  return out;
}

const stopStems = new Set(Array.from(STOP, stem));

/** Pages the request names, like `GET /api/orders`. */
export function pagesIn(task: string): string[] {
  return (task.match(/\b(?:GET|POST|PUT|PATCH|DELETE)\s+\/[^\s,;)"'`]*/g) ?? []).map((p) => p.replace(/[.:?!]+$/, "").replace(/\s+/, " "));
}

/** The words of a request that can say which code it is about, each with how the request writes it. */
export function queryWords(task: string): Map<string, string> {
  // "GET" and "api" are in every page, so of a page only the last fixed part says something.
  const plain = task.replace(/\b(?:(?:GET|POST|PUT|PATCH|DELETE)\s+)?(\/[\w:{}.-]+){2,}/g, (page) => ` ${page.split("/").filter((p) => p && !/^[:{]/.test(p)).pop() ?? ""} `);
  const words = new Map<string, string>();
  for (const part of plain.match(WORD) ?? []) {
    const w = stem(part.toLowerCase());
    if (part.length > 1 && !stopStems.has(w) && !words.has(w)) words.set(w, part.toLowerCase());
  }
  return words;
}

/** What the request repeats counts more, and the parts of one name (`DevBuddy`) count as one word together. */
function weightsOf(task: string): Map<string, number> {
  const said = new Map<string, number>();
  const parts = new Map<string, number>();
  for (const name of task.match(/[A-Za-z]+/g) ?? []) {
    const words = wordsOf(name);
    for (const w of words) {
      said.set(w, (said.get(w) ?? 0) + 1);
      parts.set(w, Math.min(parts.get(w) ?? Infinity, words.length));
    }
  }
  return new Map(Array.from(said, ([w, n]) => [w, (1 + 0.5 * Math.log(n)) / parts.get(w)!]));
}

interface Text {
  /** How often each word occurs, by how much the place counts. */
  count: Map<string, number>;
  length: number;
}

const texts = new WeakMap<SymbolNode, Text>();

function add(to: Text, text: string, weight: number): void {
  for (const w of wordsOf(text)) {
    to.count.set(w, (to.count.get(w) ?? 0) + weight);
    to.length += weight;
  }
}

function textOf(sym: SymbolNode): Text {
  let t = texts.get(sym);
  if (t) return t;
  t = { count: new Map(), length: 0 };
  add(t, sym.name, FIELD.name);
  add(t, sym.qualifiedName.slice(0, -sym.name.length), FIELD.owner);
  add(t, sym.docComment, FIELD.doc);
  add(t, sym.docComment ? sym.body.slice(sym.docComment.length) : sym.body, FIELD.body);
  texts.set(sym, t);
  return t;
}

/** BM25: rare words count more, repeats count less and less, long texts get no advantage. */
function bm25<T>(docs: Map<T, Text>, query: string[], weights: Map<string, number>): { scores: Map<T, number>; matched: Map<T, string[]> } {
  let total = 0;
  const inDocs = new Map<string, number>();
  for (const d of docs.values()) {
    total += d.length;
    for (const q of query) if (d.count.has(q)) inDocs.set(q, (inDocs.get(q) ?? 0) + 1);
  }
  const mean = total / Math.max(1, docs.size) || 1;
  const scores = new Map<T, number>();
  const matched = new Map<T, string[]>();
  for (const [key, d] of docs) {
    let score = 0;
    const hits: string[] = [];
    for (const q of query) {
      const tf = d.count.get(q);
      if (!tf) continue;
      const n = inDocs.get(q) ?? 0;
      const idf = Math.log(1 + (docs.size - n + 0.5) / (n + 0.5));
      score += ((weights.get(q) ?? 1) * idf ** RARITY * tf * (K1 + 1)) / (tf + K1 * (1 - B + (B * d.length) / mean));
      hits.push(q);
    }
    if (score > 0) {
      scores.set(key, score);
      matched.set(key, hits);
    }
  }
  return { scores, matched };
}

const isTest = (file: string): boolean =>
  // Maven and Gradle keep product code here, whatever it is called: `LoadTest.java` can be a feature.
  !/(?:^|\/)src\/main\//.test(file) &&
  (/(?:^|\/)(?:tests?|__tests__|qa|specs?)\//i.test(file) ||
    /\.(?:test|spec)\.[cm]?[jt]sx?$|_(?:test|spec)\.(?:go|rb|py)$/i.test(file) ||
    /Tests?\.(?:java|kt|cs|swift|php)$/.test(file));

/** A test that fails is about test code; "add a test" and "the load test is wrong" are about the code it tests. */
const aboutTests = (task: string): boolean =>
  /\b(?:[Ff]laky|[Ff]ailing|[Bb]roken|[Ss]low)\s+(?:\w+\s+)?(?:tests?|specs?)\b/.test(task) ||
  /(?<!\b(?:load|stress|soak|speed|performance)\s+)(?:\b[Tt]ests?|\b[Ss]pecs?|[a-z0-9_]Tests?)\s+(?:\w+\s+){0,2}(?:fail(?:s|ed|ing)?|flaky|broken|breaks?|times?\s+out)\b/.test(task);

export interface Signals {
  words: number;
  file: number;
  links: number;
  history: number;
}

export interface Ranking {
  signals: Map<string, Signals>;
  /** The request's words that were found in a symbol. */
  matched: Map<string, string[]>;
  /** Relevance of whole files, 0..1. */
  files: Map<string, number>;
}

function scaled<T>(scores: Map<T, number>): Map<T, number> {
  let max = 0;
  for (const v of scores.values()) if (v > max) max = v;
  return max > 0 ? new Map(Array.from(scores, ([k, v]) => [k, v / max])) : scores;
}

/** Files changed by earlier commits whose message shares rare words with the request. */
function fromHistory(graph: CodeGraph, query: string[], weights: Map<string, number>, commits: PastCommit[]): Map<string, number> {
  const docs = new Map<PastCommit, Text>();
  for (const c of commits) {
    const t: Text = { count: new Map(), length: 0 };
    add(t, c.message, 1);
    docs.set(c, t);
  }
  const { scores } = bm25(docs, query, weights);
  const files = new Map<string, number>();
  for (const [c, score] of scores) {
    const known = c.files.filter((f) => graph.files.has(f) && !isTest(f));
    // A commit that changed everything says little about any one file.
    for (const f of known) files.set(f, (files.get(f) ?? 0) + score / Math.sqrt(known.length));
  }
  return scaled(files);
}

export function rankSymbols(graph: CodeGraph, task: string, commits: PastCommit[] = []): Ranking {
  const asked = queryWords(task);
  const query = Array.from(asked.keys());
  const weights = weightsOf(task);
  const wantsTests = aboutTests(task);
  const damp = (file: string) => (!wantsTests && isTest(file) ? 0.35 : 1);

  const docs = new Map<string, Text>();
  const byFile = new Map<string, Text>();
  for (const sym of graph.nodes.values()) {
    docs.set(sym.id, textOf(sym));
  }
  for (const [file, info] of graph.files) {
    const t: Text = { count: new Map(), length: 0 };
    const cut = file.lastIndexOf("/") + 1;
    add(t, file.slice(cut).replace(/\.\w+$/, ""), FIELD.fileName * 4);
    add(t, file.slice(0, cut), FIELD.folder);
    let end = 0;
    for (const sym of info.symbolIds.map((id) => graph.nodes.get(id)).filter((s): s is SymbolNode => Boolean(s)).sort((a, b) => a.startLine - b.startLine || b.endLine - a.endLine)) {
      if (sym.endLine <= end) continue; // inside the one before
      end = sym.endLine;
      const own = textOf(sym);
      for (const [w, n] of own.count) t.count.set(w, (t.count.get(w) ?? 0) + n);
      t.length += own.length;
    }
    byFile.set(file, t);
  }

  const { scores, matched } = bm25(docs, query, weights);
  for (const [id, v] of scores) {
    scores.set(id, v * damp(graph.nodes.get(id)!.filePath));
    matched.set(id, matched.get(id)!.map((w) => asked.get(w)!));
  }
  const words = scaled(scores);
  const fileScores = bm25(byFile, query, weights).scores;
  for (const [f, v] of fileScores) fileScores.set(f, v * damp(f));
  const files = scaled(fileScores);
  const history = fromHistory(graph, query, weights, commits);

  // Only clear matches spread to their neighbours; a weak one would bring in half the project.
  const seeds = new Map<string, number>();
  let total = 0;
  for (const [id, v] of words) {
    const s = (v * (0.5 + 0.5 * (files.get(graph.nodes.get(id)!.filePath) ?? 0))) ** 2;
    seeds.set(id, s);
    total += s;
  }
  for (const [id, v] of seeds) seeds.set(id, v / total);
  const links = scaled(total > 0 ? graph.personalizedPageRank(seeds) : new Map<string, number>());

  const signals = new Map<string, Signals>();
  for (const sym of graph.nodes.values()) {
    signals.set(sym.id, {
      words: words.get(sym.id) ?? 0,
      file: files.get(sym.filePath) ?? 0,
      links: (links.get(sym.id) ?? 0) * damp(sym.filePath),
      history: history.get(sym.filePath) ?? 0,
    });
  }
  return { signals, matched, files };
}

export function blend(s: Signals, w: Signals = WEIGHTS): number {
  return (s.words * w.words + s.file * w.file + s.links * w.links + s.history * w.history) / (w.words + w.file + w.links + w.history);
}
