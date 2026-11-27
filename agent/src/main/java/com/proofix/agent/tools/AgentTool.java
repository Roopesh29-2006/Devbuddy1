package com.proofix.agent.tools;

import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Schema;
import com.google.genai.types.Type;
import io.reactivex.rxjava3.core.Single;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One of the agent's fixed tools: a language-neutral name and description, a small parameter
 * schema, and {@link #call} returning small JSON (a map). Our code runs it, never the model: the
 * model only asks for it. A {@link ToolException} becomes {@code {"error": message}} for the model;
 * any other failure is a bug: the {@link CrashReporter} tells the person and keeps the details
 * locally, and the model gets {@link CrashReporter#internal()} (no stack trace, no class name). Every call and its result
 * goes to the {@link ToolObserver} (the saved chat).
 */
public abstract class AgentTool extends BaseTool {

    /** One parameter: its name, JSON type, description, and whether it is required. */
    public record Param(String name, Type.Known type, String description, boolean required, Type.Known itemType,
                        Schema schema) {
        public static Param of(String name, Type.Known type, String description, boolean required) {
            return new Param(name, type, description, required, null, null);
        }

        public static Param list(String name, Type.Known itemType, String description, boolean required) {
            return new Param(name, Type.Known.ARRAY, description, required, itemType, null);
        }

        /** A parameter with its own (nested) schema; {@code schema}'s description is replaced by {@code description}. */
        public static Param schema(String name, Schema schema, String description, boolean required) {
            return new Param(name, schema.type().map(t -> t.knownEnum()).orElse(Type.Known.OBJECT), description, required,
                    null, schema.toBuilder().description(description).build());
        }
    }

    private volatile ToolObserver observer = ToolObserver.NONE;
    private volatile CrashReporter crashes = CrashReporter.NONE;
    private volatile java.util.function.Consumer<String> beforeCall = name -> { };

    protected AgentTool(String name, String description) {
        super(name, description);
    }

    /** The parameters, in order. */
    public abstract List<Param> params();

    /** Runs the tool. Throw {@link ToolException} for a message the model may see. */
    protected abstract Map<String, Object> call(Map<String, Object> args) throws ToolException;

    public void observer(ToolObserver o) {
        this.observer = o == null ? ToolObserver.NONE : o;
    }

    public void crashes(CrashReporter c) {
        this.crashes = c == null ? CrashReporter.NONE : c;
    }

    /** Runs before every call with the tool's name (tests inject a crash here). */
    public void beforeCall(java.util.function.Consumer<String> hook) {
        this.beforeCall = hook == null ? name -> { } : hook;
    }

    /** Runs the tool, turns failures into {"error": ...}, and tells the observer. */
    public final Map<String, Object> invoke(Map<String, Object> args) {
        Map<String, Object> a = args == null ? Map.of() : args;
        observer.called(name(), a);
        Map<String, Object> result;
        try {
            beforeCall.accept(name());
            result = call(a);
        } catch (ToolException e) {
            result = new LinkedHashMap<>();
            result.put("error", e.getMessage());
        } catch (RuntimeException e) {
            crashes.crashed(name(), e); // a bug: the person sees one line, the details stay in the local log
            result = CrashReporter.internal();
        }
        observer.returned(name(), result);
        return result;
    }

    @Override
    public Optional<FunctionDeclaration> declaration() {
        Map<String, Schema> props = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        for (Param p : params()) {
            if (p.schema() != null) {
                props.put(p.name(), p.schema());
                if (p.required()) required.add(p.name());
                continue;
            }
            Schema.Builder b = Schema.builder().type(p.type()).description(p.description());
            if (p.itemType() != null) b.items(Schema.builder().type(p.itemType()));
            props.put(p.name(), b.build());
            if (p.required()) required.add(p.name());
        }
        FunctionDeclaration.Builder d = FunctionDeclaration.builder().name(name()).description(description());
        if (!props.isEmpty()) { // Gemini rejects an OBJECT with empty properties: no parameters at all instead
            Schema.Builder parameters = Schema.builder().type(Type.Known.OBJECT).properties(props);
            if (!required.isEmpty()) parameters.required(required);
            d.parameters(parameters.build());
        }
        return Optional.of(d.build());
    }

    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
        return Single.fromCallable(() -> invoke(args));
    }

    // --- argument helpers -------------------------------------------------------------------

    protected static String string(Map<String, Object> args, String name, boolean required) throws ToolException {
        Object v = args.get(name);
        if (v == null || (v instanceof String s && s.isBlank())) {
            if (required) throw new ToolException(name + " is required");
            return null;
        }
        if (!(v instanceof String s)) throw new ToolException(name + " must be text");
        return s.strip();
    }

    protected static int integer(Map<String, Object> args, String name) throws ToolException {
        Object v = args.get(name);
        if (!(v instanceof Number n)) throw new ToolException(name + " must be a whole number");
        double d = n.doubleValue();
        if (d != Math.rint(d) || Math.abs(d) > 1_000_000) throw new ToolException(name + " must be a whole number");
        return (int) d;
    }

    protected static List<Integer> integers(Map<String, Object> args, String name) throws ToolException {
        Object v = args.get(name);
        if (!(v instanceof List<?> l) || l.isEmpty()) throw new ToolException(name + " must be a list of whole numbers");
        if (l.size() > 50) throw new ToolException(name + " has too many entries");
        List<Integer> out = new ArrayList<>();
        for (Object o : l) {
            if (!(o instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue()) || Math.abs(n.doubleValue()) > 1_000_000) {
                throw new ToolException(name + " must be a list of whole numbers");
            }
            out.add(n.intValue());
        }
        return out;
    }
}
