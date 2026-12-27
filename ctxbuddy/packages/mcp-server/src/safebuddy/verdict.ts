/** Every result and verdict is decided here, from recorded answers. No AI. */
import type { FixVerdict, SecurityFinding, SecurityResult } from "@ctx-compile/contract";
import { sameContent, turnedAway, worked } from "./answers.js";
import type { Answer } from "./client.js";

export interface Decision {
  result: SecurityResult;
  reason: string;
}

const withoutTimes = (s: string) => s.replace(/\d{4}-\d\d-\d\d[T ][\d:.]+(?:Z|[+-]\d\d:?\d\d)?/g, "<time>");
const changed = (before: string | null, after: string | null) => before === null || after === null ? before !== after : withoutTimes(before) !== withoutTimes(after);

/**
 * Opening a page: `leaked` is what the attacker saw and should not have. `sameIsEnough` is false where
 * the same answer for both proves nothing: a web page for two logged-in users that shows neither's data.
 */
export function decideRead(o: { attacker: string; rightUser: string; sure: boolean; got: Answer; right: Answer; leaked: string[]; sameIsEnough?: boolean }): Decision {
  const { attacker, rightUser, got, right } = o;
  if (!worked(right)) return { result: "NOT CHECKED", reason: `${rightUser} got status ${right.status} too, so there is nothing to compare with` };
  if (worked(got) && o.leaked.length > 0) return { result: "HOLE PROVEN", reason: `${attacker} got data that belongs to ${rightUser}` };
  if (worked(got) && o.sure && o.sameIsEnough !== false && sameContent(got, right)) return { result: "HOLE PROVEN", reason: `${attacker} got the same answer as ${rightUser}` };
  if (got.status >= 500) return { result: "NOT CHECKED", reason: `the app failed with status ${got.status} instead of refusing ${attacker}` };
  if (!o.sure && worked(got)) return { result: "DOESN'T APPLY", reason: "everybody may open it, and it shows nothing private" };
  return { result: "SAFE", reason: worked(got) ? `${attacker} got an answer without ${rightUser}'s data` : `${attacker} was refused (status ${got.status}); ${rightUser} was not` };
}

/** Changing or deleting one item. `before`, `after` and `afterRight` are how its owner sees it; null = gone. */
export function decideItemChange(o: {
  attacker: string;
  rightUser: string;
  got: Answer;
  right: Answer;
  before: string | null;
  after: string | null;
  afterRight: string | null;
}): Decision {
  const { attacker, rightUser, got, right } = o;
  if (changed(o.before, o.after)) return { result: "HOLE PROVEN", reason: `${attacker} ${o.after === null ? "deleted" : "changed"} an item that belongs to ${rightUser}` };
  if (got.status >= 500) return { result: "NOT CHECKED", reason: `the app failed with status ${got.status} instead of refusing ${attacker}` };
  if (changed(o.after, o.afterRight)) return { result: "SAFE", reason: `${attacker} changed nothing (status ${got.status}); the same request from ${rightUser} worked` };
  return gate(attacker, rightUser, got, right);
}

/** An action without an item: `seen` says whether its result showed up in the app. */
export function decideAction(o: { attacker: string; rightUser: string; got: Answer; right: Answer; seen: boolean }): Decision {
  const { attacker, rightUser, got, right } = o;
  if (o.seen) return { result: "HOLE PROVEN", reason: `${attacker} did what only ${rightUser} may do, and the result is in the app` };
  if (got.status >= 500) return { result: "NOT CHECKED", reason: `the app failed with status ${got.status} instead of refusing ${attacker}` };
  if (worked(right) && !worked(got)) return { result: "SAFE", reason: `${attacker} was refused (status ${got.status}); the same request from ${rightUser} worked` };
  if (worked(got) && worked(right)) return { result: "POSSIBLE", reason: `the app accepted the request from ${attacker} (status ${got.status}), but its result could not be seen on any page` };
  return gate(attacker, rightUser, got, right);
}

/** Neither request changed anything: was the attacker at least stopped earlier than the right user? */
function gate(attacker: string, rightUser: string, got: Answer, right: Answer): Decision {
  if (turnedAway(got) && !turnedAway(right)) {
    return { result: "SAFE", reason: `${attacker} was turned away (status ${got.status}); ${rightUser} got past that check (status ${right.status})` };
  }
  return {
    result: "NOT CHECKED",
    reason: `the request did not work for ${rightUser} either (status ${right.status}); put a request body for this page under \`bodies\` in safebuddy.yml`,
  };
}

export interface FixCheck {
  before: SecurityFinding[];
  after: SecurityFinding[];
  /** Differences in what normal users get. */
  broken: string[];
  testsBroke: boolean;
}

/** The verdict on a fix. `before` and `after` hold the same checks on the same pages. */
export function decideFix(o: FixCheck): { verdict: FixVerdict; reasons: string[] } {
  const holes = o.before.filter((f) => f.result === "HOLE PROVEN");
  if (holes.length === 0) return { verdict: "NOT PROVEN", reasons: ["the attack did not work on the version before the fix, so there is nothing to compare"] };
  const now = (f: SecurityFinding) => o.after.find((x) => x.id === f.id);
  const open = o.after.filter((f) => f.result === "HOLE PROVEN");
  if (open.length > 0) {
    const also = [...o.broken, ...(o.testsBroke ? ["the project's tests fail"] : [])];
    return {
      verdict: "STILL OPEN",
      reasons: [...open.map((f) => `${f.page}: ${f.reason}`), ...also.map((b) => `also broken: ${b}`)],
    };
  }
  const lost = holes.filter((f) => now(f)?.result === "NOT CHECKED").map((f) => `${f.page}: ${now(f)?.reason}`);
  const broken = [...o.broken, ...(o.testsBroke ? ["the project's tests passed before the fix and fail after it"] : [])];
  if (broken.length > 0) return { verdict: "BROKE SOMETHING", reasons: [...broken, ...lost] };
  const unsure = holes.filter((f) => !["SAFE", "DOESN'T APPLY"].includes(now(f)?.result ?? ""));
  if (unsure.length > 0) {
    return { verdict: "NOT PROVEN", reasons: unsure.map((f) => `${f.page}: ${now(f) ? `${now(f)?.result}, ${now(f)?.reason}` : "the page is gone"}`) };
  }
  return { verdict: "CLOSED", reasons: holes.map((f) => `${f.page}: ${now(f)?.reason}`) };
}
