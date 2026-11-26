package com.proofix.agent.tools;

import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.angio.LiveSettings;
import com.proofix.runner.angio.StepUpRun;

import java.io.IOException;

/**
 * Runs an already-checked step-up. The real one is the runner's {@link StepUpRun}; tests use a
 * scripted one that advances a fake clock instead of sending load.
 */
public interface StepUpExecutor {

    StepUpRun.Result run(StepUpRun.Prepared prepared, StepUpRun.Listener listener) throws AngioException, IOException;

    /** The runner's step-up: loopback only, its caps, results below the DevBuddy data folder. */
    static StepUpExecutor real(AngioPaths paths) {
        return (prepared, listener) -> StepUpRun.run(prepared, paths, LiveSettings.read(paths.live()), listener);
    }
}
