package com.proofix.agent.ui;

import com.proofix.agent.polyglot.TestLogin;
import com.proofix.agent.findings.Finding;
import com.proofix.agent.polyglot.InsideLook;
import com.proofix.agent.polyglot.PolyglotRepoService;
import com.proofix.runner.angio.AngioException;

import java.util.List;

/** The whole "can this page sustain N users?" check of a running app, the same for the page's chat and for the command. */
final class SustainCheck {
    private SustainCheck() {}

    /** {@code text}: the short answer with its reason and cause; {@code details}: the numbers, "" when nothing was measured. */
    record Outcome(Sustain.Result result, Sustain flow, InsideLook.Seen seen, String text, String details) {}

    /** The look inside the requests of a page under load. */
    interface Look {
        InsideLook.Seen see() throws AngioException;
    }

    static InsideLook.Seen look(PolyglotRepoService service, InsideLook inside, String baseUrl, String path, TestLogin login) throws AngioException {
        PolyglotRepoService.LevelRun looked = inside.open("GET", path, baseUrl, login);
        service.runQuickCheck(new PolyglotRepoService.QuickCheckRequest(baseUrl, "GET", path, null, List.of(5, 50), 5, login), null, looked);
        return inside.seen();
    }

    /** {@code inside}: null when the requests can't be looked into; {@code beforeLook}: told when that begins. */
    static Outcome run(PolyglotRepoService service, InsideLook inside, String baseUrl, String path, long users, int targetMs, String instead,
                       TestLogin login, SustainLoad.Watch watch, Runnable beforeLook) throws AngioException {
        return run(inside == null ? null : () -> look(service, inside, baseUrl, path, login), baseUrl, path, users, targetMs, instead, login, watch, beforeLook);
    }

    /** {@code look}: null when the requests can't be looked into. */
    static Outcome run(Look look, String baseUrl, String path, long users, int targetMs, String instead,
                       TestLogin login, SustainLoad.Watch watch, Runnable beforeLook) throws AngioException {
        Sustain flow = new Sustain(new SustainLoad(baseUrl, PolyglotRepoService.sanitizePathParams(path), login, watch), targetMs);
        Sustain.Result r = flow.run(users, instead);
        InsideLook.Seen seen = InsideLook.NOTHING;
        if (look != null && !r.steps().isEmpty()) {
            beforeLook.run();
            seen = look.see();
        }
        StringBuilder text = new StringBuilder(r.headline()).append("\n").append(r.reason());
        Finding cause = cause(seen);
        if (cause != null) {
            text.append(r.answer() == Sustain.Answer.CAN ? "\nWorth fixing anyway: " : "\nPossible cause: ").append(cause.text());
        } else if (!r.steps().isEmpty() && r.answer() != Sustain.Answer.CAN) {
            text.append(seen.text().isEmpty() || seen.text().startsWith("Timing only") ? "\nDevBuddy couldn't look for a cause inside the requests."
                    : "\nDevBuddy's rules found no known cause inside the requests.");
        }
        if (login != null) text.append("\n").append(TestLogin.SHARED);
        String details = r.steps().isEmpty() ? "" : flow.details(r) + (seen.text().isEmpty() ? "" : "\n" + seen.text())
                + "\n" + com.proofix.agent.app.FullSpeed.line();
        return new Outcome(r, flow, seen, text.toString(), details);
    }

    /** The first finding that names a problem; one that only says what DevBuddy can't see is none. */
    static Finding cause(InsideLook.Seen seen) {
        return seen.findings().stream().filter(f -> f.role().equals(Finding.POSSIBLE_CAUSE)).findFirst()
                .orElse(seen.findings().stream().filter(f -> f.role().equals(Finding.SYMPTOM)).findFirst().orElse(null));
    }
}
