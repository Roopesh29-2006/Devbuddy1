package com.proofix.agent.rate;

import com.proofix.runner.angio.RateLoadGenerator;
import com.proofix.runner.angio.RateStepUp;

import java.io.PrintStream;
import java.time.Duration;

/** One line as each level starts and one as it ends (numbers only, no host or path). */
public final class ConsoleProgress implements RateStepUp.Listener {
    private final PrintStream out;

    public ConsoleProgress(PrintStream out) {
        this.out = out;
    }

    @Override
    public void levelStarts(int index, double rate, Duration duration) {
        out.println("  level " + (index + 1) + ": " + Fmt.rate(rate) + " requests per second for " + duration.toSeconds() + " s ...");
    }

    @Override
    public void levelDone(int index, RateLoadGenerator.LevelResult r) {
        out.println("  level " + (index + 1) + ": sent " + Fmt.rate(r.sentRate()) + "/s, answered " + Fmt.rate(r.throughput())
                + "/s, p50 " + Fmt.ms(r.p50Nanos() / 1e6) + ", p95 " + Fmt.ms(r.p95Nanos() / 1e6) + ", p99 "
                + Fmt.ms(r.p99Nanos() / 1e6) + ", errors " + Fmt.pct(r.errorShare())
                + (r.health().limited() ? "  [limited by the test machine: " + r.health().why() + "]" : "")
                + (r.stopReason() != null ? "  [stopped: " + r.stopReason() + "]" : ""));
    }

    @Override
    public void headroomStarts(int targetRate, int upTo) {
        out.println("  the target was met: checking the headroom up to " + Fmt.rate(upTo) + " requests per second ...");
    }

    @Override
    public void rechecking(int index, double rate, Duration coolDown) {
        out.println("  level " + (index + 1) + " looks like the breaking point: re-running it once after a " + coolDown.toSeconds()
                + " s cool-down to confirm ...");
    }

    @Override
    public void recheckDone(int index, RateLoadGenerator.LevelResult r) {
        out.println("  level " + (index + 1) + " re-run: sent " + Fmt.rate(r.sentRate()) + "/s, answered " + Fmt.rate(r.throughput())
                + "/s, p95 " + Fmt.ms(r.p95Nanos() / 1e6) + ", errors " + Fmt.pct(r.errorShare())
                + (r.health().limited() ? "  [limited by the test machine: " + r.health().why() + "]" : ""));
    }
}
