package com.proofix.agent.rate;

import com.proofix.agent.setup.DevBuddyConfig;
import com.proofix.agent.setup.TestCommand;
import com.proofix.runner.angio.RateLoadGenerator;
import com.proofix.runner.angio.RateStepUp;
import com.proofix.runner.angio.RequestAuth;
import com.proofix.runner.angio.VerifiedTarget;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

/** The real signal reader: Actuator metrics every second (any mode), the flight recording (local mode, when added). */
public final class LiveSignals implements TestCommand.SignalReader {

    @Override
    public Handle start(DevBuddyConfig c, VerifiedTarget management, RequestAuth auth, Path jfrFile, boolean jfrOn) {
        MetricsSampler m = new MetricsSampler(management, MetricsSampler.actuatorBase(c.ready().healthUrl()), auth, Duration.ofSeconds(1));
        m.start();
        return new Handle() {
            Instant firstLevel;
            Instant lastLevel;
            String jfrWhy = jfrOn ? null : c.target().mode() == DevBuddyConfig.Mode.LOCAL
                    ? "the flight recording is switched off (start.jfr) or the app is started by start.command without {jvmFlags}"
                    : "no flight recording: it runs in local mode only";
            boolean dumped;

            @Override
            public void levelStarts(int index, double rate, Duration duration) {
                m.levelStarts(index, rate, duration);
                if (firstLevel == null) firstLevel = Instant.now();
            }

            @Override
            public void levelDone(int index, RateLoadGenerator.LevelResult r) {
                m.levelDone(index, r);
                lastLevel = Instant.now();
            }

            @Override
            public void beforeStop(long pid) {
                if (!jfrOn) return;
                jfrWhy = JfrSummary.dump(pid, jfrFile, Duration.ofSeconds(60));
                dumped = jfrWhy == null;
            }

            @Override
            public Signals finish(RateStepUp.Outcome outcome) {
                Signals.Metrics metrics = m.finish();
                Signals.Jfr jfr = null;
                String why = jfrWhy;
                if (outcome != null && dumped) {
                    try {
                        jfr = JfrSummary.read(jfrFile, firstLevel, lastLevel);
                    } catch (IOException | RuntimeException e) {
                        why = "the flight recording could not be read";
                    }
                } else if (outcome != null && jfrOn && why == null) {
                    why = "the flight recording was not saved";
                }
                return new Signals(metrics.series(), metrics.whyMissing(), jfr, why);
            }
        };
    }
}
