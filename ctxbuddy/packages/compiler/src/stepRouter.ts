/** Picks a model size and an effort level for one step of a task. Pure rules, no model call. */
export type StepKind = "read" | "diagnose" | "plan" | "write" | "check";
export type StepTier = "none" | "small" | "mid" | "strong";
export type StepEffort = "low" | "medium" | "high";

export interface StepRequest {
  task: string;
  /** What the step does; worked out from the task text when left out. */
  step?: StepKind;
  /** 0..1 from the compiled packet. */
  complexity?: number;
  /** Size of the whole files the step touches, from the compiled packet. */
  codeTokens?: number;
  /** How many times this same step has already failed (tests, syntax check, wrong answer). */
  failures?: number;
}

export interface StepRoute {
  step: StepKind;
  tier: StepTier;
  effort: StepEffort | null;
  /** Claude Code subagent that runs at this tier and effort; null = stay in the current chat. */
  agent: string | null;
  reason: string;
}

interface Rung {
  tier: StepTier;
  effort: StepEffort;
  agent: string;
}

/**
 * Cheapest first. Each failure moves one rung up. The step from rung 1 to 2 raises only the
 * effort, which keeps the model and so its prompt cache. `ctx-compile setup` writes one Claude
 * Code subagent per rung, because a subagent's model and effort are fixed in its file.
 */
export const RUNGS: readonly Rung[] = [
  { tier: "small", effort: "low", agent: "ctx-scout" },
  { tier: "mid", effort: "medium", agent: "ctx-builder" },
  { tier: "mid", effort: "high", agent: "ctx-builder-high" },
  { tier: "strong", effort: "high", agent: "ctx-expert" },
];

const STEP_PATTERNS: Array<[StepKind, RegExp]> = [
  ["check", /^\s*(?:please\s+)?(?:re-?)?(?:run|execute)\b.*\b(?:tests?|build|lint|type-?check|benchmarks?)\b/i],
  ["diagnose", /\b(?:slow|latency|timeouts?|debug|root cause|race condition|deadlock|memory leak|crash(?:es|ing)?|bottleneck|n\+1|why (?:is|does|do|are|did))\b/i],
  ["plan", /\b(?:plan|architect(?:ure)?|design (?:a|an|the)|redesign|refactor(?:ing)?|migrat(?:e|ion)|rewrite|restructure|trade-?offs?)\b/i],
  ["read", /^\s*(?:please\s+)?(?:explain|describe|summari[sz]e|find|list|show|where|what|which|who|how (?:does|do|is|are)|read|look (?:at|up|for))\b/i],
];

const SMALL_EDIT = /\b(?:typo|rename|comment|docstring|format(?:ting)?|bump|wording|log line)\b/i;
const WIDE_EDIT = /\b(?:all|every|everywhere|across|each)\b/i;

export const HIGH_COMPLEXITY = 0.55;
const TRIVIAL_COMPLEXITY = 0.15;
/**
 * Starting a subagent wrote about 66,000 tokens to the prompt cache in a measured session, so it
 * only pays off for work much larger than reading this much code.
 */
export const SMALL_JOB_TOKENS = 6000;

export function classifyStep(task: string): StepKind {
  return STEP_PATTERNS.find(([, re]) => re.test(task))?.[0] ?? "write";
}

function firstRung(step: StepKind, task: string, complex: boolean): [number, string] {
  switch (step) {
    case "read":
      return [0, "reading and searching need little reasoning"];
    case "plan":
      return [3, "a wrong plan costs more than a strong model"];
    case "diagnose":
    case "check":
      return [2, "finding a cause needs reasoning over little code"];
    case "write":
      if (isSmallEdit(task)) return [0, "small local edit"];
      return complex ? [2, "edit that touches several files"] : [1, "ordinary edit"];
  }
}

function isSmallEdit(task: string): boolean {
  return SMALL_EDIT.test(task) && !WIDE_EDIT.test(task);
}

export function routeStep(request: StepRequest): StepRoute {
  const { task } = request;
  const step = request.step ?? classifyStep(task);
  const failures = Math.max(0, Math.floor(request.failures ?? 0));

  if (step === "check" && failures === 0) {
    return {
      step,
      tier: "none",
      effort: null,
      agent: null,
      reason: "run the command; its exit code is the answer, so no model is needed",
    };
  }

  const complex = (request.complexity ?? 0) >= HIGH_COMPLEXITY;
  const [start, why] = firstRung(step, task, complex);
  // A failed check is what starts the diagnosis, so it does not count as a failed diagnosis.
  const climbs = step === "check" ? failures - 1 : failures;
  const rung = RUNGS[Math.min(RUNGS.length - 1, start + climbs)];

  // A subagent starts cold, so a step on little code is cheaper in the current chat.
  const small =
    (request.codeTokens !== undefined && request.codeTokens < SMALL_JOB_TOKENS) ||
    (request.complexity !== undefined && request.complexity < TRIVIAL_COMPLEXITY) ||
    (step === "write" && isSmallEdit(task));
  return {
    step,
    tier: rung.tier,
    effort: rung.effort,
    agent: small && failures === 0 ? null : rung.agent,
    reason:
      climbs > 0
        ? `${why}; moved up after ${failures} failure(s)`
        : small && failures === 0
          ? `${why}; small job, so starting a subagent would cost more than it saves`
          : why,
  };
}
