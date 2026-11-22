package com.proofix.runner.graph;

import java.util.List;
import java.util.Map;

/**
 * What one parsed Java source contributes to the code graph, copied out of the syntax tree
 * (which is then dropped). Names, types as written, lines and counts only: no string literals,
 * no expression text, no @Value text (only the env-style placeholder names in it).
 *
 * @param imports         simple name -> fully qualified name (single-type imports)
 * @param staticImports   member name -> declaring class (single static imports)
 */
public record GraphSummary(String packageName, Map<String, String> imports, List<String> wildcardImports,
                           Map<String, String> staticImports, List<String> staticWildcards, List<TypeInfo> types) {

    public GraphSummary {
        imports = Map.copyOf(imports);
        wildcardImports = List.copyOf(wildcardImports);
        staticImports = Map.copyOf(staticImports);
        staticWildcards = List.copyOf(staticWildcards);
        types = List.copyOf(types);
    }

    public enum Kind { CLASS, INTERFACE, ENUM, RECORD }

    /**
     * A declared type. {@code fqn} is the canonical name (Outer.Inner nested); {@code outer} the
     * enclosing type's fqn or null; {@code memberTypes} the simple names of its member types.
     */
    public record TypeInfo(String fqn, String outer, Kind kind, boolean isAbstract, List<SuperRef> supertypes,
                           int line, List<FieldInfo> fields, List<MethodInfo> methods, List<String> memberTypes) {
        public TypeInfo {
            supertypes = List.copyOf(supertypes);
            fields = List.copyOf(fields);
            methods = List.copyOf(methods);
            memberTypes = List.copyOf(memberTypes);
        }

        public String simpleName() {
            return fqn.substring(fqn.lastIndexOf('.') + 1);
        }

        /** Interfaces and abstract classes: a call through them may reach several implementations. */
        public boolean polymorphic() {
            return kind == Kind.INTERFACE || isAbstract;
        }
    }

    /** A supertype as written (type arguments dropped); extendsClause false for implements. */
    public record SuperRef(String name, boolean extendsClause, int line) {}

    /** A field (or record component) with its declared type as written. */
    public record FieldInfo(String name, String type, int line, List<ValueRef> values) {
        public FieldInfo {
            values = List.copyOf(values);
        }
    }

    /**
     * An @Value on the field, or on a constructor parameter assigned to it: the env-style
     * placeholder names it reads ([A-Z][A-Z0-9_]*) and the annotation line.
     */
    public record ValueRef(List<String> names, int line) {
        public ValueRef {
            names = List.copyOf(names);
        }
    }

    /**
     * A method. {@code paramTypes} are as written (generics dropped; a varargs parameter ends in
     * "..."). {@code line} is the line of the method name.
     */
    public record MethodInfo(String name, List<String> paramTypes, boolean varargs, boolean hasBody, boolean isStatic,
                             int line, List<Call> calls, List<Read> fieldReads, List<EnvRead> getenvs) {
        public MethodInfo {
            paramTypes = List.copyOf(paramTypes);
            calls = List.copyOf(calls);
            fieldReads = List.copyOf(fieldReads);
            getenvs = List.copyOf(getenvs);
        }

        /** name(Type,Type...) with types as written: unique per declaring type, so overloads differ. */
        public String signature() {
            return name + "(" + String.join(",", paramTypes) + ")";
        }

        /** Whether a call with {@code argc} arguments can bind to this method. */
        public boolean accepts(int argc) {
            int n = paramTypes.size();
            return varargs ? argc >= n - 1 : argc == n;
        }
    }

    /** How the receiver of a call was written. */
    public enum Recv {
        /** foo(): this class, its superclasses, enclosing classes, then static imports. */
        IMPLICIT,
        /** this.foo() */
        THIS,
        /** super.foo() */
        SUPER,
        /** x.foo() where x is no local or parameter: a field, else a type name. */
        NAME,
        /** this.x.foo(): a field only. */
        THIS_FIELD,
        /** x.foo() where x is a local or parameter with a declared type ({@code type}). */
        LOCAL,
        /** x.foo() where x is declared with {@code var}. */
        VAR,
        /** a.b.C.foo(): a dotted name, resolved as a qualified type. */
        QUALIFIED,
        /** Anything else (a call result, an array element, an untyped lambda parameter, ...). */
        OTHER
    }

    /**
     * A method call inside a method body. {@code target} is the receiver name for NAME,
     * THIS_FIELD and QUALIFIED; {@code type} the declared type for LOCAL.
     */
    public record Call(Recv recv, String target, String type, String name, int argc, int line) {}

    /** A read of one of the enclosing type's own fields. */
    public record Read(String field, int line) {}

    /** System.getenv("NAME") with a literal env-style name. */
    public record EnvRead(String name, int line) {}
}
