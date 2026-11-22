package com.proofix.runner.graph;

import com.proofix.runner.graph.GraphSummary.Call;
import com.proofix.runner.graph.GraphSummary.MethodInfo;
import com.proofix.runner.graph.GraphSummary.SuperRef;
import com.proofix.runner.graph.TypeIndex.Entry;
import com.proofix.runner.graph.TypeIndex.FieldHit;
import com.proofix.runner.graph.TypeIndex.Resolved;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Resolves one call to its targets in user code, without a symbol solver. The receiver type comes
 * from this/implicit (same class), a field's declared type, a parameter or typed local, or a static
 * {@code Type.method}; anything else is unresolved. Targets match by method name and argument count.
 * Several overloads: POSSIBLE to each. Interface or abstract receiver: a method with a body is
 * CERTAIN, otherwise POSSIBLE to that method in every concrete user implementation. Spring Data
 * repositories are implemented by Spring: their methods are CERTAIN targets, inherited ones as one
 * synthetic method per name.
 */
public final class CallResolver {

    public sealed interface Outcome permits ToUser, ToLibrary, Unresolved {}

    /** Calls into user code. */
    public record ToUser(List<Target> targets) implements Outcome {
        public ToUser {
            targets = List.copyOf(targets);
        }
    }

    /** A call on a type outside user code (a library or the JDK). */
    public record ToLibrary(Resolved type) implements Outcome {}

    /** The receiver or target could not be determined; counted in graph.unresolvedCalls. */
    public record Unresolved(String why) implements Outcome {}

    /**
     * A target method. {@code method} is null for a synthetic repository method named
     * {@code name} (declared by Spring Data, not in the source). {@code implementation} is the
     * clause by which the implementing class joins the hierarchy (POSSIBLE implementation edges).
     */
    public record Target(Entry owner, MethodInfo method, String name, Certainty certainty, String rule,
                         Entry implementation, SuperRef implementationRef) {}

    /** A Spring Data repository: its family and the clause extending the Spring Data base type. */
    public record Repository(GraphRules.RepoFamily family, Entry declaring, SuperRef ref) {}

    private record Hit(Entry owner, MethodInfo method) {}

    private final TypeIndex index;

    public CallResolver(TypeIndex index) {
        this.index = index;
    }

    public Outcome resolve(Entry self, Call c) {
        return switch (c.recv()) {
            case IMPLICIT -> implicit(self, c);
            case THIS -> lookup(self, c, true, "call-this");
            case SUPER -> {
                Resolved sup = index.superclass(self);
                if (sup == null) yield new ToLibrary(new Resolved(null, "Object", "java.lang.Object"));
                yield sup.isUser() ? lookup(sup.user(), c, false, "call-super") : new ToLibrary(sup);
            }
            case NAME -> {
                FieldHit f = fieldInScope(self, c.target());
                if (f != null) yield typed(index.resolve(f.field().type(), f.owner()), c, "call-field");
                if (Character.isUpperCase(c.target().charAt(0))) yield statically(index.resolve(c.target(), self), c);
                yield new Unresolved("receiver is not a field, local or type");
            }
            case THIS_FIELD -> {
                FieldHit f = index.field(self, c.target());
                yield f == null ? new Unresolved("no such field")
                        : typed(index.resolve(f.field().type(), f.owner()), c, "call-field");
            }
            case LOCAL -> typed(index.resolve(c.type(), self), c, "call-local");
            case VAR -> new Unresolved("receiver declared with var");
            case QUALIFIED -> {
                String head = c.target().substring(0, c.target().indexOf('.'));
                if (Character.isLowerCase(head.charAt(0)) && fieldInScope(self, head) != null) {
                    yield new Unresolved("receiver is a field of a field");
                }
                yield statically(index.resolve(c.target(), self), c);
            }
            case OTHER -> new Unresolved("receiver expression is not resolvable without types");
        };
    }

    /** The repository a user interface is (directly or through user interfaces), or null. */
    public Repository repository(Entry t) {
        if (t.type().kind() != GraphSummary.Kind.INTERFACE) return null;
        for (Entry e : index.ancestry(t)) {
            for (TypeIndex.Super s : index.supertypes(e)) {
                if (s.resolved().isUser()) continue;
                GraphRules.RepoFamily f = GraphRules.repository(s.resolved().simple(), s.resolved().fqn());
                if (f != null) return new Repository(f, e, s.ref());
            }
        }
        return null;
    }

    private Outcome implicit(Entry self, Call c) {
        for (Entry e : index.enclosing(self)) {
            if (!declared(e, c.name(), c.argc()).isEmpty() || repository(e) != null && e == self) {
                return lookup(e, c, true, "call-implicit");
            }
        }
        GraphSummary s = self.unit().summary();
        String cls = s.staticImports().get(c.name());
        if (cls != null) return statically(index.resolve(cls, self), c);
        for (String w : new TreeSet<>(s.staticWildcards())) {
            Resolved r = index.resolve(w, self);
            if (r.isUser() && !declared(r.user(), c.name(), c.argc()).isEmpty()) return lookup(r.user(), c, false, "call-static");
        }
        return new Unresolved("no method of that name in the class or its enclosing classes");
    }

    private Outcome typed(Resolved r, Call c, String rule) {
        if (r.isUser()) return lookup(r.user(), c, true, rule);
        if (r.simple() == null || r.simple().equals("?") || r.simple().equals(GraphSummarizer.VAR)) {
            return new Unresolved("receiver type unknown");
        }
        return new ToLibrary(r);
    }

    private Outcome statically(Resolved r, Call c) {
        return r.isUser() ? lookup(r.user(), c, false, "call-static") : new ToLibrary(r);
    }

    private Outcome lookup(Entry recv, Call c, boolean virtual, String rule) {
        List<Hit> matches = declared(recv, c.name(), c.argc());
        boolean overload = matches.size() > 1;
        if (repository(recv) != null) {
            if (matches.isEmpty()) {
                return new ToUser(List.of(new Target(recv, null, c.name(), Certainty.CERTAIN, "call-repository", null, null)));
            }
            List<Target> out = new ArrayList<>();
            for (Hit h : matches) {
                out.add(new Target(h.owner(), h.method(), h.method().name(), overload ? Certainty.POSSIBLE : Certainty.CERTAIN,
                        overload ? "call-overload" : "call-repository", null, null));
            }
            return new ToUser(out);
        }
        if (matches.isEmpty()) return new Unresolved("no method with that name and argument count");

        Map<String, Target> out = new LinkedHashMap<>();
        for (Hit h : matches) {
            if (!virtual || !recv.type().polymorphic() || h.method().hasBody()) {
                add(out, new Target(h.owner(), h.method(), h.method().name(),
                        overload ? Certainty.POSSIBLE : Certainty.CERTAIN, overload ? "call-overload" : rule, null, null));
                continue;
            }
            for (TypeIndex.Implementation impl : index.concreteSubtypes(recv)) {
                for (Hit body : withBody(impl.type(), c.name(), c.argc())) {
                    add(out, new Target(body.owner(), body.method(), body.method().name(), Certainty.POSSIBLE,
                            "call-implementation", impl.type(), impl.ref()));
                }
            }
        }
        if (out.isEmpty()) return new Unresolved("abstract method without a user implementation");
        return new ToUser(new ArrayList<>(out.values()));
    }

    private static void add(Map<String, Target> out, Target t) {
        String key = t.owner().fqn() + "." + t.method().signature();
        Target prev = out.get(key);
        if (prev == null || prev.certainty() == Certainty.POSSIBLE && t.certainty() == Certainty.CERTAIN) out.put(key, t);
    }

    /** Methods named {@code name} accepting {@code argc}, on the nearest type of the ancestry that has any. */
    private List<Hit> declared(Entry t, String name, int argc) {
        for (Entry e : index.ancestry(t)) {
            List<Hit> hits = new ArrayList<>();
            for (MethodInfo m : e.type().methods()) if (m.name().equals(name) && m.accepts(argc)) hits.add(new Hit(e, m));
            if (!hits.isEmpty()) return hits;
        }
        return List.of();
    }

    /** Like {@link #declared} but only methods with a body: what an implementation actually runs. */
    private List<Hit> withBody(Entry t, String name, int argc) {
        for (Entry e : index.ancestry(t)) {
            List<Hit> hits = new ArrayList<>();
            for (MethodInfo m : e.type().methods()) {
                if (m.name().equals(name) && m.accepts(argc) && m.hasBody()) hits.add(new Hit(e, m));
            }
            if (!hits.isEmpty()) return hits;
        }
        return List.of();
    }

    /** A field visible by simple name: on the class or its supertypes, then on enclosing classes. */
    private FieldHit fieldInScope(Entry self, String name) {
        for (Entry e : index.enclosing(self)) {
            FieldHit f = index.field(e, name);
            if (f != null) return f;
        }
        return null;
    }
}
