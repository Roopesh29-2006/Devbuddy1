package com.proofix.agent;

import com.proofix.runner.angio.StepUp;

import java.time.Duration;
import java.util.List;

/**
 * Every threshold, tolerance, limit and default of the agent, in one place. Other classes refer to
 * these (some keep their old names as aliases). Nothing here is about one app: names come from the
 * map and the runs, numbers from the measurements.
 */
public final class Thresholds {
    private Thresholds() {}

    // --- findings (findings.Findings); "more than" unless said otherwise ---------------------------
    /** MANY_DB_CALLS: more than this many database calls per request. */
    public static final double MANY_DB_CALLS_PER_REQUEST = 10;
    /** POOL_WAIT: the wait for a connection is more than this share of the request time. */
    public static final double POOL_WAIT_SHARE = 0.30;
    /** SLOW_DB_STEP: at most this many calls per request ... */
    public static final double SLOW_STEP_MAX_CALLS = 3;
    /** ... and more than this many ms per call. */
    public static final double SLOW_STEP_MS_PER_CALL = 100;
    /** UNEXPLAINED_TIME: more than this share of the time unmatched. */
    public static final double UNEXPLAINED_SHARE = 0.20;

    // --- the response-time target (verdict.Target, verdict.Verdict) --------------------------------
    public static final int DEFAULT_TARGET_P95_MS = 1000;
    public static final int MIN_TARGET_P95_MS = 50;
    public static final int MAX_TARGET_P95_MS = 60_000;
    /** A level meets the target only with an error share below this (the runner's breaking threshold). */
    public static final double MAX_ERROR_SHARE_FOR_TARGET = StepUp.ERROR_SHARE;

    // --- the evidence guard (evidence.NumberCheck, report.ReportValidator) -------------------------
    /** Relative tolerance for every comparison. */
    public static final double RELATIVE_TOLERANCE = 0.01;
    /** Absolute tolerance for milliseconds. */
    public static final double MS_TOLERANCE = 1;
    /** Absolute tolerance for a percent, in percentage points. */
    public static final double PERCENT_POINTS_TOLERANCE = 0.5;
    /** Absolute tolerance for a reference value that is a count (rounding, 41.6 cited as 42). */
    public static final double COUNT_VALUE_TOLERANCE = 0.5;
    /** The half-a-unit-of-the-last-digit rule applies from this many significant digits. */
    public static final int LAST_DIGIT_RULE_MIN_SIGNIFICANT_DIGITS = 2;

    // --- model calls (model.RetryingLlm, ChatSession) ----------------------------------------------
    public static final String DEFAULT_MODEL = "gemini-3.5-flash-lite";
    public static final int MODEL_RETRIES = 3;
    public static final List<Duration> MODEL_RETRY_WAITS = List.of(Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(8));
    public static final Duration MODEL_CALL_TIMEOUT = Duration.ofSeconds(90);
    public static final int MAX_MODEL_CALLS_PER_QUESTION = 30;
    public static final int MAX_MODEL_CALLS_PER_CORRECTION = 5;
    /** Model calls for the one nudge to call submit_report after a turn with fresh tests. */
    public static final int MAX_MODEL_CALLS_PER_NUDGE = 10;

    // --- tests per chat (budget.Budget, tools.StepUpTool) ------------------------------------------
    public static final int MAX_TESTS_PER_CHAT = 5;
    public static final Duration MAX_TEST_TIME_PER_CHAT = Duration.ofMinutes(10);
    public static final int MIN_SECONDS_PER_LEVEL = 5;
    public static final int MAX_SECONDS_PER_LEVEL = 120;
    public static final Duration PER_LEVEL_OVERHEAD = Duration.ofSeconds(3);

    // --- the app DevBuddy starts (app.AppController, app.ReadyCheck) -------------------------------
    public static final int DEFAULT_APP_READY_TIMEOUT_S = 120;
    public static final int MIN_APP_READY_TIMEOUT_S = 5;
    public static final int MAX_APP_READY_TIMEOUT_S = 600;
    /** How often the ready check looks (the only waiting DevBuddy does for the app). */
    public static final Duration APP_READY_POLL = Duration.ofMillis(500);
    /** One HTTP look at the app. */
    public static final Duration APP_PROBE_TIMEOUT = Duration.ofSeconds(2);
    /** The connect attempt of the port check before a start. */
    public static final Duration PORT_CHECK_TIMEOUT = Duration.ofMillis(500);
    /** After its server process is ended, how long a start command gets to clean up and exit by itself. */
    public static final Duration APP_STOP_GRACE = Duration.ofSeconds(20);

    // --- the person's tests in a proof (proof.ProveTool) -------------------------------------------
    public static final int DEFAULT_TEST_TIMEOUT_S = 600;
    public static final int MIN_TEST_TIMEOUT_S = 30;
    public static final int MAX_TEST_TIMEOUT_S = 3600;
    /** A fix proof: p95 must improve by at least this share (same-code runs varied about 10-15%); worse by this much is WORSE. */
    public static final double FIX_MIN_IMPROVEMENT = 0.20;
    /** A proof's step-up when the chat has none yet: these levels ... */
    public static final List<Integer> PROOF_DEFAULT_LEVELS = List.of(10, 25, 50, 100);
    /** ... at this many seconds each. */
    public static final int PROOF_DEFAULT_SECONDS = 20;

    // --- setting experiments (settings.Settings) ---------------------------------------------------
    /** The pool size an experiment may set: at least this ... */
    public static final int POOL_SIZE_MIN = 1;
    /** ... at most this ... */
    public static final int POOL_SIZE_MAX = 100;
    /** ... and at most this many times the current size. */
    public static final int POOL_SIZE_MAX_FACTOR = 5;
    /** The current pool size assumed when the map does not say (HikariCP's default; the result says it was assumed). */
    public static final int POOL_SIZE_IF_UNKNOWN = 10;
    /** Baseline vs experiment (experiment.Comparison): the wait must fall by at least this share ... */
    public static final double EXPERIMENT_WAIT_DROP = 0.50;
    /** ... CAPACITY: and the average time by at least this share ... */
    public static final double EXPERIMENT_TOTAL_DROP = 0.20;
    /** ... with database time rising by less than this share; QUEUE_MOVED: rising by at least this share. */
    public static final double EXPERIMENT_DB_RISE = 0.25;
    /** NO_EFFECT also when the baseline's wait was already under this share of the time. */
    public static final double EXPERIMENT_MIN_WAIT_SHARE = 0.10;
    /** INCONCLUSIVE when either run has at least this error share at the compared level. */
    public static final double EXPERIMENT_MAX_ERROR_SHARE = 0.01;
    /** The summary says "improved" / "got worse" / "rose" / "fell" from this relative change on, else "barely changed" / "stayed near". */
    public static final double EXPERIMENT_NOTICEABLE_CHANGE = 0.05;

    // --- the DevBuddy page's flow graph (ui.FlowBuilder) ------------------------------------------
    /** A step's colour: neutral below this share of the request time ... */
    public static final double FLOW_WARN_SHARE = 0.10;
    /** ... amber up to this share, red above it (the share is always written in the step too). */
    public static final double FLOW_BAD_SHARE = 0.40;
    /** At most this many steps are drawn; the rest are grouped as "other steps". */
    public static final int FLOW_MAX_NODES = 12;
    /** At most this many dots on screen; one dot then stands for several calls. */
    public static final int FLOW_MAX_DOTS = 400;
    /** A dot crosses an edge in this many seconds at least ... */
    public static final double FLOW_MIN_TRAVEL_S = 0.6;
    /** ... and at most (longer calls move slower). */
    public static final double FLOW_MAX_TRAVEL_S = 3.0;

    // --- sizes of what goes to the model and to disk -----------------------------------------------
    public static final int MAX_STEPS_SHOWN = 60;
    public static final int MAX_RUNS_SHOWN = 30;
    public static final int MAX_HOTSPOTS_SHOWN = 12;
    public static final int MAX_CLAIM_TEXT = 600;
    public static final int MAX_ERROR_MESSAGE = 400;
    public static final int MAX_BODY_BYTES = 64 * 1024;
    public static final long MAX_CHAT_FILE_BYTES = 8L * 1024 * 1024;
    public static final int MAX_RESUME_CONTEXT_CHARS = 20_000;
}
