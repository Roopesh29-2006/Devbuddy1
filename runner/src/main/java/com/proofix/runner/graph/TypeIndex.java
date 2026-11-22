package com.proofix.runner.graph;

import com.proofix.runner.graph.GraphSummary.FieldInfo;
import com.proofix.runner.graph.GraphSummary.SuperRef;
import com.proofix.runner.graph.GraphSummary.TypeInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Every type declared in the user's sources ("user code"), and name resolution in Java's order
 * without a classpath: member types of the type and its enclosing types, single-type imports,
 * the same package, on-demand imports, then the name as written. A name that does not resolve to
 * user code is external (a library or the JDK); its fully qualified name is known only when an
 * import or the source spells it out.
 */
public final class TypeIndex {

    /** A user type and the file that declares it. */
    public record Entry(TypeInfo type, SourceUnit unit) {
        public String fqn() {
            return type.fqn();
        }
    }

    /** A resolved name: {@code user} for user code, else external with {@code fqn} when known. */
    public record Resolved(Entry user, String simple, String fqn) {
        public boolean isUser() {
            return user != null;
        }
    }

    /** A supertype of a user type, resolved; {@code ref} is the extends/implements clause. */
    public record Super(SuperRef ref, Resolved resolved) {}

    /** A field found on a type or one of its user supertypes. */
    public record FieldHit(Entry owner, FieldInfo field) {}

    private final Map<String, Entry> byFqn = new TreeMap<>();
    private final Map<String, List<Super>> supers = new HashMap<>();
    private final Map<String, List<Sub>> subs = new HashMap<>();

    /** A direct user subtype and the clause that declares the relation. */
    private record Sub(Entry type, SuperRef ref) {}

    public TypeIndex(List<SourceUnit> units) {
        for (SourceUnit u : units) {
            for (TypeInfo t : u.summary().types()) byFqn.putIfAbsent(t.fqn(), new Entry(t, u));
        }
        for (Entry e : byFqn.values()) {
            List<Super> list = new ArrayList<>();
            for (SuperRef r : e.type().supertypes()) {
                Resolved res = resolve(r.name(), e);
                list.add(new Super(r, res));
                if (res.isUser() && !res.user().fqn().equals(e.fqn())) {
                    subs.computeIfAbsent(res.user().fqn(), k -> new ArrayList<>()).add(new Sub(e, r));
                }
            }
            supers.put(e.fqn(), List.copyOf(list));
        }
    }

    public Entry get(String fqn) {
        return byFqn.get(fqn);
    }

    public List<Entry> all() {
        return List.copyOf(byFqn.values());
    }

    public List<Super> supertypes(Entry e) {
        return supers.getOrDefault(e.fqn(), List.of());
    }

    /** Resolves a type name as written (generics already dropped) in the context of a user type. */
    public Resolved resolve(String written, Entry ctx) {
        if (written == null || written.isEmpty() || written.endsWith("[]") || written.equals("?")
                || Character.isLowerCase(written.charAt(0)) && !written.contains(".")) {
            return new Resolved(null, written, null); // primitive, array, var or unknown
        }
        int dot = written.indexOf('.');
        if (dot > 0) {
            String head = written.substring(0, dot);
            String rest = written.substring(dot);
            if (Character.isUpperCase(head.charAt(0))) {
                Resolved h = resolve(head, ctx);
                if (h.isUser()) {
                    Entry nested = byFqn.get(h.user().fqn() + rest);
                    return nested != null ? user(nested) : new Resolved(null, simple(written), null);
                }
                if (h.fqn() != null) return external(h.fqn() + rest);
                return new Resolved(null, simple(written), null);
            }
            Entry direct = byFqn.get(written);
            return direct != null ? user(direct) : external(written);
        }
        for (Entry scope = ctx; scope != null; scope = scope.type().outer() == null ? null : byFqn.get(scope.type().outer())) {
            if (scope.type().simpleName().equals(written)) return user(scope);
            Entry member = byFqn.get(scope.fqn() + "." + written);
            if (member != null) return user(member);
        }
        GraphSummary s = ctx.unit().summary();
        String imported = s.imports().get(written);
        if (imported != null) {
            Entry e = byFqn.get(imported);
            return e != null ? user(e) : external(imported);
        }
        Entry samePackage = byFqn.get(s.packageName().isEmpty() ? written : s.packageName() + "." + written);
        if (samePackage != null) return user(samePackage);
        List<String> wildcards = new ArrayList<>(new TreeSet<>(s.wildcardImports()));
        for (String w : wildcards) {
            Entry e = byFqn.get(w + "." + written);
            if (e != null) return user(e);
        }
        // One on-demand import and the name is in no user package: it most likely comes from there.
        if (wildcards.size() == 1) return external(wildcards.get(0) + "." + written);
        return new Resolved(null, written, null);
    }

    /** The field named {@code name} on the type or its user supertypes (nearest first), else null. */
    public FieldHit field(Entry t, String name) {
        for (Entry e : ancestry(t)) {
            for (FieldInfo f : e.type().fields()) if (f.name().equals(name)) return new FieldHit(e, f);
        }
        return null;
    }

    /** The type followed by its user supertypes, breadth first, each once. */
    public List<Entry> ancestry(Entry t) {
        Map<String, Entry> seen = new LinkedHashMap<>();
        Deque<Entry> queue = new ArrayDeque<>();
        queue.add(t);
        while (!queue.isEmpty()) {
            Entry e = queue.poll();
            if (seen.putIfAbsent(e.fqn(), e) != null) continue;
            for (Super s : supertypes(e)) if (s.resolved().isUser()) queue.add(s.resolved().user());
        }
        return List.copyOf(seen.values());
    }

    /** The type followed by its enclosing types, innermost first. */
    public List<Entry> enclosing(Entry t) {
        List<Entry> out = new ArrayList<>();
        for (Entry e = t; e != null; e = e.type().outer() == null ? null : byFqn.get(e.type().outer())) out.add(e);
        return out;
    }

    /** The direct superclass (extends clause of a class), resolved, or null. */
    public Resolved superclass(Entry t) {
        if (t.type().kind() != GraphSummary.Kind.CLASS) return null;
        for (Super s : supertypes(t)) if (s.ref().extendsClause()) return s.resolved();
        return null;
    }

    /** A user subtype (transitively) and the clause by which it extends or implements its parent. */
    public record Implementation(Entry type, SuperRef ref) {}

    /** Every transitive user subtype that is a concrete class, enum or record, in fqn order. */
    public List<Implementation> concreteSubtypes(Entry t) {
        Map<String, Implementation> out = new TreeMap<>();
        Set<String> seen = new TreeSet<>();
        Deque<Entry> queue = new ArrayDeque<>();
        queue.add(t);
        seen.add(t.fqn());
        while (!queue.isEmpty()) {
            Entry e = queue.poll();
            for (Sub s : subs.getOrDefault(e.fqn(), List.of())) {
                if (!seen.add(s.type().fqn())) continue;
                if (!s.type().type().polymorphic()) out.put(s.type().fqn(), new Implementation(s.type(), s.ref()));
                queue.add(s.type());
            }
        }
        return List.copyOf(out.values());
    }

    private static Resolved user(Entry e) {
        return new Resolved(e, e.type().simpleName(), e.fqn());
    }

    private static Resolved external(String fqn) {
        return new Resolved(null, simple(fqn), fqn);
    }

    private static String simple(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }
}
