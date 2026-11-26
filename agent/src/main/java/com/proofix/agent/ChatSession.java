package com.proofix.agent;

import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.events.Event;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.LlmCallsLimitExceededException;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.sessions.Session;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.budget.Budget;
import com.proofix.agent.chats.ChatStore;
import com.proofix.agent.model.RetryingLlm;
import com.proofix.agent.report.ReportTool;
import com.proofix.agent.report.ReportValidator;
import com.proofix.agent.tools.AgentTool;
import com.proofix.agent.tools.ReadTools;
import com.proofix.agent.tools.StepUpExecutor;
import com.proofix.agent.tools.StepUpTool;
import com.proofix.agent.tools.ToolObserver;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One chat: the ADK runner with the fixed tools, the per-chat budget, and the saved chat. Every
 * user message, agent reply, tool call and result, approval and report is saved as it happens.
 */
public final class ChatSession {

    /** Model calls per question at most (ADK's RunConfig limit). */
    public static final int MAX_MODEL_CALLS = 30;
    static final String APP = "devbuddy";
    static final String USER = "local";

    public enum Outcome { ANSWERED, MODEL_RATE_LIMITED, MODEL_UNAVAILABLE, CALL_LIMIT, FAILED }

    public static String rateLimitedLine(String id) {
        return "Gemini is rate-limiting your key; your chat is saved, resume with chat --resume " + id;
    }

    public static String unavailableLine(String id) {
        return "Gemini is not answering right now (server errors); your chat is saved, resume with chat --resume " + id;
    }

    private final PrintStream out;
    private final ChatStore.Chat chat;
    private final Budget budget;
    private final ReportTool reportTool;
    private final InMemoryRunner runner;
    private final Session session;
    private String context;

    /**
     * {@code model} is wrapped in {@link RetryingLlm} by the caller; {@code context} (or null) is
     * the earlier conversation of a resumed chat, sent once with the first question.
     */
    public ChatSession(Path graph, String baseUrl, byte[] body, BaseLlm model, Approver approver, StepUpExecutor executor,
                       Budget budget, PrintStream out, ChatStore.Chat chat, String context) {
        this.out = out;
        this.chat = chat;
        this.budget = budget;
        this.context = context;
        Approver logged = p -> {
            boolean yes = approver.approve(p);
            save("approval", map("question", p.question().strip(), "answer", yes ? "y" : "n"));
            return yes;
        };
        List<AgentTool> tools = new ArrayList<>(ReadTools.all(graph));
        tools.add(new StepUpTool(graph, baseUrl, body, budget, logged, executor, out));
        this.reportTool = new ReportTool(new ReportValidator(graph), out,
                (r, verified, text) -> save("report", map("verified", verified, "report", r.toJson())));
        tools.add(reportTool);
        ToolObserver observer = new ToolObserver() {
            @Override
            public void called(String tool, Map<String, Object> args) {
                save("tool_call", map("tool", tool, "args", args));
            }

            @Override
            public void returned(String tool, Map<String, Object> result) {
                save("tool_result", map("tool", tool, "result", result));
                if (tool.equals("run_stepup")) saveBudget();
            }
        };
        for (AgentTool t : tools) t.observer(observer);
        LlmAgent agent = DevBuddyAgent.build(model, tools);
        this.runner = new InMemoryRunner(agent, APP);
        this.session = runner.sessionService().createSession(APP, USER).blockingGet();
    }

    /** The full list of tool names (fixed). */
    public static List<String> toolNames() {
        return List.of("list_pages", "describe_page", "list_runs", "run_hotspots", "run_stepup", "submit_report");
    }

    /** One question: runs the agent until it answers, prints its replies, saves everything. */
    public Outcome ask(String question) {
        save("user", map("text", question));
        reportTool.reset();
        String message = question;
        if (context != null) {
            message = context + "\n\nThe person's new question: " + question;
            context = null;
        }
        RunConfig config = RunConfig.builder().setMaxLlmCalls(MAX_MODEL_CALLS).build();
        try {
            runner.runAsync(USER, session.id(), Content.fromParts(Part.fromText(message)), config)
                    .blockingForEach(this::onEvent);
            return Outcome.ANSWERED;
        } catch (RuntimeException e) {
            RetryingLlm.ModelUnavailableException down = find(e, RetryingLlm.ModelUnavailableException.class);
            if (down != null) {
                String line = down.rateLimited() ? rateLimitedLine(chat.id()) : unavailableLine(chat.id());
                save("notice", map("text", line));
                out.println(line);
                return down.rateLimited() ? Outcome.MODEL_RATE_LIMITED : Outcome.MODEL_UNAVAILABLE;
            }
            if (find(e, LlmCallsLimitExceededException.class) != null) {
                String line = "DevBuddy stopped: this question used its " + MAX_MODEL_CALLS + " model calls. Ask again, or ask something narrower.";
                save("notice", map("text", line));
                out.println(line);
                return Outcome.CALL_LIMIT;
            }
            String line = "DevBuddy stopped unexpectedly (" + e.getClass().getSimpleName() + "); your chat is saved, resume with chat --resume " + chat.id();
            save("notice", map("text", line));
            out.println(line);
            return Outcome.FAILED;
        }
    }

    private void onEvent(Event e) {
        if (!DevBuddyAgent.NAME.equals(e.author()) || !e.functionCalls().isEmpty()) return;
        StringBuilder text = new StringBuilder();
        e.content().flatMap(Content::parts).ifPresent(parts -> {
            for (Part p : parts) {
                if (p.thought().orElse(false)) continue;
                p.text().ifPresent(text::append);
            }
        });
        String t = text.toString().strip();
        if (t.isEmpty()) return;
        out.println();
        out.println("DevBuddy> " + t);
        save("agent", map("text", t));
    }

    private static <T extends Throwable> T find(Throwable t, Class<T> type) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (type.isInstance(c)) return type.cast(c);
            if (c.getCause() == c) break;
        }
        return null;
    }

    private void saveBudget() {
        try {
            chat.budget(budget.testsUsed(), budget.timeUsed());
        } catch (ChatStore.StoreException e) {
            out.println("chat: warning: " + e.getMessage());
        }
    }

    private void save(String type, Map<String, Object> fields) {
        try {
            chat.add(type, fields);
        } catch (ChatStore.StoreException e) {
            out.println("chat: warning: " + e.getMessage());
        }
    }

    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    /**
     * The earlier conversation of a saved chat, for a resumed session: what was asked, answered,
     * measured and reported (tool results of tests and reports in full, read tools by name only).
     */
    public static String context(ChatStore.Chat chat) {
        StringBuilder s = new StringBuilder("(Earlier in this chat, for context. Tests already run in this chat: ")
                .append(chat.testsUsed()).append(" of ").append(Budget.MAX_TESTS).append(".)\n");
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        for (Map<String, Object> e : chat.entries()) {
            String line;
            try {
                line = switch (String.valueOf(e.get("type"))) {
                    case "user" -> "The person: " + e.get("text");
                    case "agent" -> "You: " + e.get("text");
                    case "approval" -> "Asked: " + e.get("question") + " Answer: " + e.get("answer");
                    case "tool_result" -> "run_stepup".equals(e.get("tool")) ? "run_stepup result: " + om.writeValueAsString(e.get("result")) : null;
                    case "report" -> "Report shown (verified " + e.get("verified") + "): " + om.writeValueAsString(e.get("report"));
                    default -> null;
                };
            } catch (com.fasterxml.jackson.core.JsonProcessingException x) {
                line = null;
            }
            if (line != null) s.append(line).append('\n');
        }
        String all = s.toString();
        int max = 20_000;
        return all.length() <= max ? all.strip() : "(Earlier in this chat, shortened.)\n" + all.substring(all.length() - max).strip();
    }

    /** Reprints a saved chat for the person (what they said, the replies, approvals and reports). */
    public static void reprint(ChatStore.Chat chat, PrintStream out) {
        for (Map<String, Object> e : chat.entries()) {
            switch (String.valueOf(e.get("type"))) {
                case "user" -> out.println("you> " + e.get("text"));
                case "agent" -> out.println("DevBuddy> " + e.get("text"));
                case "approval" -> out.println(e.get("question") + " " + e.get("answer"));
                case "notice" -> out.println(e.get("text"));
                case "report" -> {
                    if (e.get("report") instanceof Map<?, ?> m) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> args = (Map<String, Object>) m;
                        com.proofix.agent.report.Report r = com.proofix.agent.report.Report.parse(args, new ArrayList<>());
                        out.print(com.proofix.agent.report.ReportRenderer.render(r, Boolean.TRUE.equals(e.get("verified"))
                                ? List.of() : List.of("this report was shown unverified when it was made")));
                    }
                }
                default -> { }
            }
        }
    }
}
