package com.proofix.agent.questions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.models.BaseLlm;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.budget.Budget;
import com.proofix.agent.chats.Redact;
import com.proofix.agent.model.RetryingLlm;
import com.proofix.agent.polyglot.AppAgain;
import com.proofix.agent.polyglot.PolyglotRepoService;
import com.proofix.agent.polyglot.TestLogin;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoginLostException;
import com.proofix.runner.polyglot.PolyglotEndpoint;
import io.reactivex.rxjava3.core.Scheduler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** "What could break my app?" from the approval to the saved result. Nothing is tested here; it only asks. */
public final class QuestionRun {

    static final Duration MOST = Duration.ofMinutes(15);
    /** The AI model that gets the facts. */
    public static String model(java.util.function.UnaryOperator<String> env) {
        String name = env.apply(com.proofix.agent.ChatOptions.MODEL_ENV);
        return name == null || name.isBlank() ? com.proofix.agent.Thresholds.DEFAULT_MODEL : name.strip();
    }

    static final String NO_KEY = "There is no key for Google's AI (" + com.proofix.agent.ApiKey.ENV + " is not set), so nothing was opened and nobody was asked.";

    /**
     * The one approval. The person also says that the app uses a test database. {@code blind}: why DevBuddy can't look inside
     * the app, said before anything runs; null when it can. {@code all}: every page of the app, {@code pages}: those it may open.
     * {@code starts}: how often the app is started again, each time with one login when there is a test login.
     */
    public record Proposal(long all, int pages, int closed, boolean login, String model, Duration estimate, boolean namesOnly, String blind, int starts) implements Approver.Ask {
        @Override
        public String question() {
            List<String> lines = new java.util.ArrayList<>();
            if (blind != null) {
                lines.add("The questions will be weak: DevBuddy can't look inside your app, because " + blind + ". It will only know how long the pages take."
                        + (blind.contains("tracing packages") ? " For better questions say no, start the app again and say yes to installing the tracing packages." : ""));
            }
            lines.add("What could break your app?");
            lines.add("- DevBuddy opens up to " + pages + " of its " + all + (all == 1 ? " page" : " pages") + (login ? ", with the test login that is open." : ", without a login."));
            lines.add(namesOnly ? "- Each page is opened twice." : (starts > 0 ? "- Each page, once with DevBuddy's tracing and once without: " : "- Each page: ") + FactCollector.USERS.get(0) + " user for " + FactCollector.SECONDS + " s, then " + FactCollector.USERS.get(1)
                    + " users for " + FactCollector.SECONDS + " s.");
            if (starts > 0) lines.add("- DevBuddy starts your app again " + times(starts) + (starts == 1 ? ", because its tracing makes pages slower." : ", because its tracing makes pages slower and your code has changed since the start.")
                    + (login ? " It logs in " + times(starts) + (starts == 1 ? "" : ", once after each start") + ". If a login fails, it stops and never tries again." : ""));
            long minutes = Math.min(MOST.toMinutes(), (estimate.toSeconds() + 59) / 60);
            lines.add("- It takes up to " + minutes + (minutes == 1 ? " minute." : " minutes."));
            lines.add("- Opening a page can write something, for example a visit."
                    + (closed == 0 ? "" : " " + closed + (closed == 1 ? " page whose name says so stays closed." : " pages whose names say so stay closed.")));
            lines.add("- Google's AI gets page names" + (namesOnly ? "" : ", function names and numbers") + " (" + model + ", at most " + CallLimit.MOST + " calls).");
            lines.add("- It never gets your code, SQL, values, cookies or passwords.");
            lines.add("Is this a test database, not real customers' data?");
            lines.add("Yes: start. No: stop. [y/n] ");
            return String.join("\n", lines);
        }
    }

    private static String times(int n) {
        return n == 1 ? "once" : n + " times";
    }

    /** {@code model}: null without a key. */
    public record Ai(BaseLlm model, String name, RetryingLlm.Sleeper sleeper, Scheduler timer, Redact redact) {}

    private final PolyglotRepoService service;
    private final AppAgain app;
    private final String baseUrl;
    private final TestLogin login;
    private final Approver approver;
    private final Ai ai;
    private final Clock clock;
    private final BooleanSupplier stopped;
    private final Predicate<String> secret;
    private final BiConsumer<String, Map<String, Object>> events;

    public QuestionRun(PolyglotRepoService service, AppAgain app, String baseUrl, TestLogin login, Approver approver, Ai ai, Clock clock,
                       BooleanSupplier stopped, Predicate<String> secret, BiConsumer<String, Map<String, Object>> events) {
        this.service = service;
        this.app = app;
        this.baseUrl = baseUrl;
        this.login = login;
        this.approver = approver;
        this.ai = ai;
        this.clock = clock;
        this.stopped = stopped;
        this.secret = secret;
        this.events = events;
    }

    static final String BLIND = "DevBuddy couldn't look inside your app, so it knows only how long the pages take: no database calls, no calculating time. "
            + "So the questions are weak.";
    private static final String FIXED = " Here are 3 fixed questions. They are the same for every app.";

    /** What the {@code questions_done} event says; also saved, with the model's name. */
    public Map<String, Object> run(List<PolyglotEndpoint> pages, boolean namesOnly) throws InterruptedException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model", ai.name());
        out.put("namesOnly", namesOnly);
        if (ai.model() == null) return without(out, NO_KEY, true);
        int open = FactCollector.openable(pages).size();
        if (open == 0) return without(out, "DevBuddy found no page that it may open.", true);
        AppAgain used = namesOnly ? AppAgain.asItRuns(null, login) : app;
        int starts = used.starts();
        String blindBefore = namesOnly || starts > 0 ? null : inside() == null ? "it has no tracing for this start" : inside().off();
        Duration estimate = Duration.ofSeconds(Math.min(MOST.toSeconds(), 60 + starts * FactCollector.START.toSeconds()
                + (namesOnly ? 1 : FactCollector.ONE_PAGE.toSeconds() * (starts > 0 ? 2 : 1)) * open));
        if (approver == null || !approver.approve(new Proposal(pages.stream().map(PolyglotEndpoint::path).distinct().count(), open, FactCollector.reading(pages).size() - open, login != null, ai.name(), estimate, namesOnly, blindBefore, starts))) {
            return without(out, "You said no, so nothing was opened and nothing was sent.", false);
        }
        Instant begun = clock.instant();
        FactCollector.Facts facts;
        try {
            facts = new FactCollector(service, used, baseUrl, Budget.of(clock, 1, FactCollector.MOST), stopped, this::progress).collect(pages, namesOnly);
        } catch (AppAgain.NotStarted e) {
            return without(out, e.getMessage() + " Nothing was sent to the AI.", !e.stopped);
        } catch (LoginLostException e) {
            return without(out, TestLogin.LOST + ". Nothing was sent to the AI.", true);
        } catch (FactCollector.StoppedException e) {
            return without(out, "You pressed Stop, so DevBuddy stopped too. Nothing was sent to the AI.", false);
        } catch (AngioException e) {
            return without(out, "DevBuddy couldn't open the pages: " + e.getMessage(), true);
        }
        out.put("pages", facts.sheets().stream().map(s -> Map.of("id", s.id(), "page", s.page(), "sentAs", s.name(), "facts", s.facts().stream().map(f -> Map.of("id", f.id(), "kind", f.kind().name(), "text", f.text())).toList())).toList());
        out.put("notLooked", facts.notLooked().stream().map(n -> Map.of("page", n.page(), "why", n.why())).toList());
        if (facts.sheets().isEmpty()) return without(out, "DevBuddy could measure no page, so nothing was sent to the AI. The list says why.", true);
        boolean blind = !namesOnly && facts.sheets().stream().flatMap(s -> s.facts().stream())
                .noneMatch(f -> f.measured() && (f.kind() == Fact.Kind.DB_CALLS || f.kind() == Fact.Kind.CALCULATING));
        if (blind) {
            out.put("blind", BLIND);
            if (blindBefore == null) events.accept("notice", Map.of("text", BLIND)); // else the approval said it
        }
        progress("Asking the AI about " + facts.sheets().size() + " pages...");
        QuestionAgent.Outcome o = new QuestionAgent(ai.model(), ai.name(), ai.sleeper(), ai.timer(), clock, begun.plus(MOST), line -> events.accept("notice", Map.of("text", line)), secret, ai.redact())
                .run(facts.sheets(), namesOnly, q -> events.accept("question", q.json()));
        out.put("picked", o.picked().stream().map(QuestionAgent.Picked::json).toList());
        out.put("healthy", o.healthy().stream().map(QuestionAgent.Picked::json).toList());
        out.put("questions", o.questions().stream().map(Question::json).toList());
        out.put("best", o.best().stream().map(Question::id).toList());
        out.put("bestByCode", o.bestByCode());
        out.put("rejected", o.rejected().stream().map(Question.Rejected::json).toList());
        out.put("calls", o.calls());
        out.put("mostCalls", CallLimit.MOST);
        out.put("tokens", o.tokens());
        out.put("tokensComplete", o.tokensComplete());
        out.put("busyAnswers", o.busyAnswers());
        out.put("busy", o.busy());
        out.put("seconds", Duration.between(begun, clock.instant()).toSeconds());
        if (o.questions().isEmpty()) fixed(out, o.trouble() != null ? o.trouble() : nothing(o));
        else if (o.trouble() != null) out.put("trouble", o.trouble() + " The questions are not complete.");
        save(out, o.sent(), begun);
        return out;
    }

    /** Why the AI answered and still no question can be shown. */
    private static String nothing(QuestionAgent.Outcome o) {
        if (o.picked().isEmpty()) return "The AI picked no suspicious page, so it wrote no question. That doesn't mean that nothing can break.";
        Map<String, Long> why = new java.util.TreeMap<>();
        o.rejected().forEach(r -> why.merge(r.reason(), 1L, Long::sum));
        String most = why.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse("");
        return "The AI picked " + o.picked().size() + (o.picked().size() == 1 ? " page" : " pages") + ", but no question of it could be used"
                + (most.isEmpty() ? "." : ". Most often: " + most + ".");
    }

    private static void fixed(Map<String, Object> out, String why) {
        out.put("trouble", why + FIXED);
        out.put("fixed", FixedQuestions.ALL);
    }

    private com.proofix.agent.polyglot.InsideLook inside() {
        return app.first().inside();
    }

    private void progress(String text) {
        events.accept("questions_progress", Map.of("text", text));
    }

    private static Map<String, Object> without(Map<String, Object> out, String why, boolean fixed) {
        if (fixed) fixed(out, why);
        else out.put("trouble", why);
        out.put("questions", List.of());
        out.put("calls", 0);
        out.put("tokens", 0);
        return out;
    }

    /** In DevBuddy's own folder, with the texts that went to the AI, so the person can read them. */
    private void save(Map<String, Object> out, List<String> sent, Instant begun) {
        try {
            Path dir = Files.createDirectories(service.paths().root().resolve("questions"));
            Map<String, Object> all = new LinkedHashMap<>();
            all.put("startedAt", begun.toString());
            all.putAll(out);
            all.put("instruction", QuestionAgent.INSTRUCTION);
            all.put("sent", sent);
            Path file = dir.resolve(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault()).format(begun) + "-" + UUID.randomUUID().toString().substring(0, 6) + ".json");
            Files.write(file, new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsBytes(all));
            out.put("saved", file.toString());
        } catch (IOException e) {
            out.put("saved", "");
        }
    }
}
