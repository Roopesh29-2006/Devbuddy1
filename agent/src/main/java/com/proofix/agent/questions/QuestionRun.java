package com.proofix.agent.questions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.models.BaseLlm;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.budget.Budget;
import com.proofix.agent.chats.Redact;
import com.proofix.agent.model.RetryingLlm;
import com.proofix.agent.polyglot.InsideLook;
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
    static final String NO_KEY = "There is no key for Google's AI (" + com.proofix.agent.ApiKey.ENV + " is not set), so nothing was opened and nobody was asked. Here are 3 fixed questions.";

    /** The one approval. The person also says that the app uses a test database. */
    public record Proposal(int pages, int closed, boolean login, String model, Duration estimate, boolean namesOnly) implements Approver.Ask {
        @Override
        public String question() {
            return "What could break your app? DevBuddy opens up to " + pages + (pages == 1 ? " page" : " pages") + " of your app"
                    + (namesOnly ? ", twice each" : ", each with " + FactCollector.USERS.get(0) + " user and then with " + FactCollector.USERS.get(1) + " users for " + FactCollector.SECONDS + " s")
                    + (login ? ", with the test login that is open" : ", without a login") + ". This takes about " + Approver.roughly(estimate) + ", at most " + MOST.toMinutes()
                    + " min. Then page names" + (namesOnly ? "" : ", function names and numbers") + " go to Google's AI (" + model + ", at most " + CallLimit.MOST
                    + " calls); never your code, SQL, values, cookies or passwords. Opening a page can write something, for example a visit"
                    + (closed == 0 ? "." : "; " + closed + (closed == 1 ? " page whose name says" : " pages whose names say") + " so stay closed.")
                    + " Is this a test database, not real customers' data? Yes: start. No: stop. [y/n] ";
        }
    }

    /** {@code model}: null without a key. */
    public record Ai(BaseLlm model, String name, RetryingLlm.Sleeper sleeper, Scheduler timer, Redact redact) {}

    private final PolyglotRepoService service;
    private final InsideLook inside;
    private final String baseUrl;
    private final TestLogin login;
    private final Approver approver;
    private final Ai ai;
    private final Clock clock;
    private final BooleanSupplier stopped;
    private final Predicate<String> secret;
    private final BiConsumer<String, Map<String, Object>> events;

    public QuestionRun(PolyglotRepoService service, InsideLook inside, String baseUrl, TestLogin login, Approver approver, Ai ai, Clock clock,
                       BooleanSupplier stopped, Predicate<String> secret, BiConsumer<String, Map<String, Object>> events) {
        this.service = service;
        this.inside = inside;
        this.baseUrl = baseUrl;
        this.login = login;
        this.approver = approver;
        this.ai = ai;
        this.clock = clock;
        this.stopped = stopped;
        this.secret = secret;
        this.events = events;
    }

    /** What the {@code questions_done} event says; also saved, with the model's name. */
    static final String BLIND = "DevBuddy couldn't look inside your app, so it knows only how long the pages take: no database calls, no calculating time. "
            + "The questions will be weaker. When you started the app, did you say no to installing DevBuddy's tracing packages?";

    public Map<String, Object> run(List<PolyglotEndpoint> pages, boolean namesOnly) throws InterruptedException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model", ai.name());
        out.put("namesOnly", namesOnly);
        if (ai.model() == null) return without(out, NO_KEY, true);
        int open = FactCollector.openable(pages).size();
        if (open == 0) return without(out, "DevBuddy found no page that it may open.", false);
        Duration estimate = Duration.ofSeconds(Math.min(MOST.toSeconds(), 60 + (namesOnly ? 1 : FactCollector.ONE_PAGE.toSeconds()) * open));
        if (approver == null || !approver.approve(new Proposal(open, FactCollector.reading(pages).size() - open, login != null, ai.name(), estimate, namesOnly))) {
            return without(out, "You said no, so nothing was opened and nothing was sent.", false);
        }
        Instant begun = clock.instant();
        FactCollector.Facts facts;
        try {
            facts = new FactCollector(service, inside, baseUrl, login, Budget.of(clock, 1, FactCollector.MOST), stopped, this::progress).collect(pages, namesOnly);
        } catch (LoginLostException e) {
            return without(out, TestLogin.LOST + ". Nothing was sent to the AI.", false);
        } catch (FactCollector.StoppedException e) {
            return without(out, "You pressed Stop, so DevBuddy stopped too. Nothing was sent to the AI.", false);
        } catch (AngioException e) {
            return without(out, "DevBuddy couldn't open the pages: " + e.getMessage(), false);
        }
        out.put("pages", facts.sheets().stream().map(s -> Map.of("id", s.id(), "page", s.page(), "sentAs", s.name(), "facts", s.facts().stream().map(f -> Map.of("id", f.id(), "kind", f.kind().name(), "text", f.text())).toList())).toList());
        out.put("notLooked", facts.notLooked().stream().map(n -> Map.of("page", n.page(), "why", n.why())).toList());
        if (facts.sheets().isEmpty()) return without(out, "No page could be opened, so nothing was sent to the AI.", false);
        boolean blind = !namesOnly && facts.sheets().stream().flatMap(s -> s.facts().stream())
                .noneMatch(f -> f.measured() && (f.kind() == Fact.Kind.DB_CALLS || f.kind() == Fact.Kind.CALCULATING));
        if (blind) {
            out.put("blind", BLIND);
            events.accept("notice", Map.of("text", BLIND));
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
        if (o.trouble() != null) out.put("trouble", o.trouble() + (o.questions().isEmpty() ? " Here are 3 fixed questions." : " The questions are not complete."));
        if (o.trouble() != null && o.questions().isEmpty()) out.put("fixed", FixedQuestions.ALL);
        save(out, o.sent(), begun);
        return out;
    }

    private void progress(String text) {
        events.accept("questions_progress", Map.of("text", text));
    }

    private static Map<String, Object> without(Map<String, Object> out, String why, boolean fixed) {
        out.put("trouble", why);
        out.put("questions", List.of());
        out.put("calls", 0);
        out.put("tokens", 0);
        if (fixed) out.put("fixed", FixedQuestions.ALL);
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
