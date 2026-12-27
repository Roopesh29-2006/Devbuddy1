/** Reading answers: was this person refused, and does the answer hold somebody else's data? No AI. */
import type { Answer } from "./client.js";
import { hideCards } from "./data/kinds.js";

const LOGIN_PLACE = /\/(?:log-?in|sign-?in|auth|session)\b/i;

/** Turned away because of who they are, not because the request was wrong. */
export function turnedAway(a: Answer): boolean {
  if (a.status === 401 || a.status === 403) return true;
  if (a.status >= 300 && a.status < 400) return LOGIN_PLACE.test(String(a.headers.location ?? ""));
  // A login form. "Change password" has such a field too, but its visitor can log out.
  return a.status === 200 && /<input[^>]+type=["']?password/i.test(a.text) && !/log-?out|sign-?out/i.test(a.text);
}

/** Many apps answer 200 and say in the body that it failed. */
function saysFailed(json: unknown): boolean {
  if (typeof json !== "object" || json === null || Array.isArray(json)) return false;
  const o = json as Record<string, unknown>;
  if (o.success === false || o.ok === false) return true;
  if (typeof o.status === "string" && /^(?:fail|failed|error|denied|unauthorized|forbidden)$/i.test(o.status)) return true;
  return Boolean(o.error) && !("data" in o);
}

export function worked(a: Answer): boolean {
  if (turnedAway(a) || saysFailed(a.json)) return false;
  return a.status >= 200 && a.status < 400;
}

const MIN_LENGTH = 5;
const DATE = /^\d{4}-\d\d-\d\d(?:[T ][\d:.]+(?:Z|[+-]\d\d:?\d\d)?)?$/;

/** The texts in an answer that can belong to one person: JSON strings, or the visible text of a page. */
export function textsOf(a: Answer): ReadonlySet<string> {
  let texts = read.get(a);
  if (!texts) read.set(a, (texts = findTexts(a)));
  return texts;
}

/** The same answers are compared many times. */
const read = new WeakMap<Answer, ReadonlySet<string>>();

function findTexts(a: Answer): Set<string> {
  const out = new Set<string>();
  const add = (s: string) => {
    const t = s.replace(/\s+/g, " ").trim();
    if (t.length >= MIN_LENGTH && t.length <= 300 && !DATE.test(t)) out.add(t);
  };
  if (a.json !== undefined) {
    const walk = (v: unknown): void => {
      if (typeof v === "string") add(v);
      else if (typeof v === "object" && v !== null) Object.values(v).forEach(walk);
    };
    walk(a.json);
    return out;
  }
  if (!/html/i.test(a.type)) return out;
  const visible = a.text.replace(/<(script|style|head)\b[\s\S]*?<\/\1>/gi, " ");
  for (const part of visible.split(/<[^>]*>/)) add(part);
  for (const [, value] of visible.matchAll(/<input\b(?![^>]*type=["']?hidden)[^>]*\bvalue="([^"]*)"/gi)) add(value);
  return out;
}

export const inBoth = (a: ReadonlySet<string>, b: ReadonlySet<string>): string[] => [...a].filter((x) => b.has(x));

/** The answer with everything that differs from run to run taken out, for comparing two versions of the app. */
export function steady(a: Answer): string {
  const text = a.json !== undefined ? JSON.stringify(a.json) : [...textsOf(a)].join("\n");
  return text
    .replace(/\bsb[abx][0-9a-z]{8}\b/g, "<marker>")
    .replace(/\d{4}-\d\d-\d\d[T ][\d:.]+(?:Z|[+-]\d\d:?\d\d)?/g, "<time>")
    .replace(/\b(?:[0-9a-f]{8}-[0-9a-f-]{27}|[0-9a-f]{16,}|1[6-9]\d{8,11})\b/gi, "<id>");
}

export const sameContent = (a: Answer, b: Answer): boolean => a.status === b.status && steady(a) === steady(b) && steady(a).length > 2;

/** For reports: emails, phone numbers and anything that looks like a key are hidden. */
export function hidePrivate(text: string, max = 300): string {
  const hidden = hideCards(text)
    .replace(/\s+/g, " ")
    .replace(/[\w.+-]+@([\w-]+\.)+\w+/g, "<email>")
    .replace(/"(password|pass|pwd|hash|secret|token|api_?key|auth_token|phone)"\s*:\s*"[^"]*"/gi, '"$1":"<hidden>"')
    .replace(/\beyJ[\w-]+\.[\w-]+\.[\w-]*/g, "<token>")
    .replace(/\b[0-9a-f]{24,}\b/gi, "<hidden>");
  return hidden.length > max ? `${hidden.slice(0, max)}...` : hidden;
}
