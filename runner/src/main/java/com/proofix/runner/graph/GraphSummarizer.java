package com.proofix.runner.graph;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.proofix.runner.config.spring.Placeholders;
import com.proofix.runner.graph.GraphSummary.Call;
import com.proofix.runner.graph.GraphSummary.EnvRead;
import com.proofix.runner.graph.GraphSummary.FieldInfo;
import com.proofix.runner.graph.GraphSummary.Kind;
import com.proofix.runner.graph.GraphSummary.MethodInfo;
import com.proofix.runner.graph.GraphSummary.Read;
import com.proofix.runner.graph.GraphSummary.Recv;
import com.proofix.runner.graph.GraphSummary.SuperRef;
import com.proofix.runner.graph.GraphSummary.TypeInfo;
import com.proofix.runner.graph.GraphSummary.ValueRef;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Copies what the code graph needs out of one compilation unit: types, supertypes, fields,
 * methods and the calls, field reads and getenv names inside method bodies. Nothing is resolved
 * here beyond the method's own locals and parameters. Calls inside constructors, initializers,
 * anonymous classes and local classes are not recorded.
 */
public final class GraphSummarizer {
    private GraphSummarizer() {}

    /** Marks a local whose type is unknown (untyped lambda parameter) or declared twice differently. */
    static final String UNKNOWN = "?";
    static final String VAR = "var";
    private static final String[] VALUE = {"Value", "org.springframework.beans.factory.annotation.Value"};
    private static final String SYSTEM = "java.lang.System";

    private record FileCtx(Map<String, String> staticImports, List<String> staticWildcards) {}

    public static GraphSummary summarize(CompilationUnit cu) {
        String pkg = cu.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
        Map<String, String> imports = new HashMap<>();
        List<String> wildcards = new ArrayList<>();
        Map<String, String> staticImports = new HashMap<>();
        List<String> staticWildcards = new ArrayList<>();
        for (ImportDeclaration i : cu.getImports()) {
            String name = i.getNameAsString();
            int dot = name.lastIndexOf('.');
            if (i.isStatic()) {
                if (i.isAsterisk()) staticWildcards.add(name);
                else if (dot > 0) staticImports.put(name.substring(dot + 1), name.substring(0, dot));
            } else if (i.isAsterisk()) {
                wildcards.add(name);
            } else {
                imports.put(name.substring(dot + 1), name);
            }
        }
        FileCtx ctx = new FileCtx(staticImports, staticWildcards);
        List<TypeInfo> types = new ArrayList<>();
        for (TypeDeclaration<?> t : cu.getTypes()) type(ctx, t, pkg, null, types);
        return new GraphSummary(pkg, imports, wildcards, staticImports, staticWildcards, types);
    }

    private static void type(FileCtx ctx, TypeDeclaration<?> t, String pkg, String outer, List<TypeInfo> out) {
        Kind kind;
        boolean isAbstract = false;
        List<SuperRef> supers = new ArrayList<>();
        if (t instanceof ClassOrInterfaceDeclaration c) {
            kind = c.isInterface() ? Kind.INTERFACE : Kind.CLASS;
            isAbstract = c.isAbstract();
            for (ClassOrInterfaceType s : c.getExtendedTypes()) supers.add(new SuperRef(erase(s), true, line(s)));
            for (ClassOrInterfaceType s : c.getImplementedTypes()) supers.add(new SuperRef(erase(s), false, line(s)));
        } else if (t instanceof EnumDeclaration e) {
            kind = Kind.ENUM;
            for (ClassOrInterfaceType s : e.getImplementedTypes()) supers.add(new SuperRef(erase(s), false, line(s)));
        } else if (t instanceof RecordDeclaration r) {
            kind = Kind.RECORD;
            for (ClassOrInterfaceType s : r.getImplementedTypes()) supers.add(new SuperRef(erase(s), false, line(s)));
        } else {
            return; // annotation declarations: no calls of interest
        }
        String fqn = outer != null ? outer + "." + t.getNameAsString()
                : pkg.isEmpty() ? t.getNameAsString() : pkg + "." + t.getNameAsString();

        Map<String, FieldInfo> fields = new LinkedHashMap<>();
        if (t instanceof RecordDeclaration r) {
            for (Parameter p : r.getParameters()) {
                fields.put(p.getNameAsString(), new FieldInfo(p.getNameAsString(), erase(p.getType()), line(p), List.of()));
            }
        }
        for (FieldDeclaration f : t.getFields()) {
            ValueRef v = value(f.getAnnotations());
            for (VariableDeclarator d : f.getVariables()) {
                fields.put(d.getNameAsString(), new FieldInfo(d.getNameAsString(), erase(d.getType()), line(d),
                        v == null ? List.of() : List.of(v)));
            }
        }
        for (BodyDeclaration<?> m : t.getMembers()) {
            if (m instanceof ConstructorDeclaration c) constructorValues(c, fields);
        }

        List<MethodInfo> methods = new ArrayList<>();
        for (MethodDeclaration m : t.getMethods()) methods.add(method(ctx, m, fields.keySet()));

        List<String> members = new ArrayList<>();
        for (BodyDeclaration<?> m : t.getMembers()) {
            if (m instanceof TypeDeclaration<?> td) members.add(td.getNameAsString());
        }
        out.add(new TypeInfo(fqn, outer, kind, isAbstract, supers, line(t.getName()), new ArrayList<>(fields.values()),
                methods, members));
        for (BodyDeclaration<?> m : t.getMembers()) {
            if (m instanceof TypeDeclaration<?> td) type(ctx, td, pkg, fqn, out);
        }
    }

    /** A constructor parameter annotated @Value and assigned to a field gives that field the value. */
    private static void constructorValues(ConstructorDeclaration c, Map<String, FieldInfo> fields) {
        Map<String, ValueRef> params = new HashMap<>();
        for (Parameter p : c.getParameters()) {
            ValueRef v = value(p.getAnnotations());
            if (v != null) params.put(p.getNameAsString(), v);
        }
        if (params.isEmpty()) return;
        for (AssignExpr a : c.getBody().findAll(AssignExpr.class)) {
            if (a.getOperator() != AssignExpr.Operator.ASSIGN || !(a.getValue() instanceof NameExpr v)) continue;
            ValueRef ref = params.get(v.getNameAsString());
            if (ref == null) continue;
            String field = null;
            if (a.getTarget() instanceof FieldAccessExpr fa && fa.getScope() instanceof ThisExpr th
                    && th.getTypeName().isEmpty()) {
                field = fa.getNameAsString();
            } else if (a.getTarget() instanceof NameExpr n && !params.containsKey(n.getNameAsString())) {
                field = n.getNameAsString();
            }
            FieldInfo f = field == null ? null : fields.get(field);
            if (f == null) continue;
            List<ValueRef> values = new ArrayList<>(f.values());
            values.add(ref);
            fields.put(field, new FieldInfo(f.name(), f.type(), f.line(), values));
        }
    }

    private static MethodInfo method(FileCtx ctx, MethodDeclaration m, Set<String> ownFields) {
        List<String> params = new ArrayList<>();
        boolean varargs = false;
        Map<String, String> locals = new HashMap<>();
        for (Parameter p : m.getParameters()) {
            String type = erase(p.getType());
            if (p.isVarArgs()) {
                varargs = true;
                params.add(type + "...");
                local(locals, p.getNameAsString(), type + "[]");
            } else {
                params.add(type);
                local(locals, p.getNameAsString(), type);
            }
        }
        List<Call> calls = new ArrayList<>();
        List<Read> reads = new ArrayList<>();
        List<EnvRead> getenvs = new ArrayList<>();
        Optional<BlockStmt> body = m.getBody();
        if (body.isPresent()) {
            BlockStmt b = body.get();
            for (VariableDeclarator d : b.findAll(VariableDeclarator.class)) {
                if (d.getParentNode().orElse(null) instanceof VariableDeclarationExpr) {
                    local(locals, d.getNameAsString(), erase(d.getType()));
                }
            }
            for (Parameter p : b.findAll(Parameter.class)) local(locals, p.getNameAsString(), erase(p.getType()));
            for (TypePatternExpr p : b.findAll(TypePatternExpr.class)) local(locals, p.getNameAsString(), erase(p.getType()));

            boolean staticGetenv = SYSTEM.equals(ctx.staticImports().get("getenv"))
                    || ctx.staticWildcards().contains(SYSTEM);
            for (MethodCallExpr c : b.findAll(MethodCallExpr.class)) {
                if (nested(c, m)) continue;
                calls.add(call(c, locals));
                getenv(c, staticGetenv).ifPresent(getenvs::add);
            }
            Set<String> seen = new LinkedHashSet<>();
            for (NameExpr n : b.findAll(NameExpr.class)) {
                String name = n.getNameAsString();
                if (ownFields.contains(name) && !locals.containsKey(name) && !nested(n, m) && seen.add(name + "@" + line(n))) {
                    reads.add(new Read(name, line(n)));
                }
            }
            for (FieldAccessExpr f : b.findAll(FieldAccessExpr.class)) {
                String name = f.getNameAsString();
                if (f.getScope() instanceof ThisExpr th && th.getTypeName().isEmpty() && ownFields.contains(name)
                        && !nested(f, m) && seen.add(name + "@" + line(f))) {
                    reads.add(new Read(name, line(f)));
                }
            }
        }
        return new MethodInfo(m.getNameAsString(), params, varargs, body.isPresent(), m.isStatic(), line(m.getName()),
                calls, reads, getenvs);
    }

    private static void local(Map<String, String> locals, String name, String type) {
        String prev = locals.putIfAbsent(name, type);
        if (prev != null && !prev.equals(type)) locals.put(name, UNKNOWN);
    }

    /** True when the node sits in an anonymous or local class inside the method (another body). */
    private static boolean nested(Node n, MethodDeclaration root) {
        Node p = n.getParentNode().orElse(null);
        while (p != null && p != root) {
            if (p instanceof BodyDeclaration<?>) return true;
            p = p.getParentNode().orElse(null);
        }
        return false;
    }

    private static Call call(MethodCallExpr c, Map<String, String> locals) {
        String name = c.getNameAsString();
        int argc = c.getArguments().size();
        int line = line(c);
        if (c.getScope().isEmpty()) return new Call(Recv.IMPLICIT, null, null, name, argc, line);
        Expression s = c.getScope().get();
        if (s instanceof ThisExpr th) {
            return th.getTypeName().isEmpty() ? new Call(Recv.THIS, null, null, name, argc, line)
                    : new Call(Recv.OTHER, null, null, name, argc, line);
        }
        if (s instanceof SuperExpr sp) {
            return sp.getTypeName().isEmpty() ? new Call(Recv.SUPER, null, null, name, argc, line)
                    : new Call(Recv.OTHER, null, null, name, argc, line);
        }
        if (s instanceof NameExpr n) {
            String v = n.getNameAsString();
            String type = locals.get(v);
            if (type == null) return new Call(Recv.NAME, v, null, name, argc, line);
            if (type.equals(VAR)) return new Call(Recv.VAR, v, null, name, argc, line);
            if (type.equals(UNKNOWN)) return new Call(Recv.OTHER, null, null, name, argc, line);
            return new Call(Recv.LOCAL, v, type, name, argc, line);
        }
        if (s instanceof FieldAccessExpr f) {
            if (f.getScope() instanceof ThisExpr th && th.getTypeName().isEmpty()) {
                return new Call(Recv.THIS_FIELD, f.getNameAsString(), null, name, argc, line);
            }
            String dotted = dotted(f);
            if (dotted != null && !locals.containsKey(dotted.substring(0, dotted.indexOf('.')))) {
                return new Call(Recv.QUALIFIED, dotted, null, name, argc, line);
            }
        }
        return new Call(Recv.OTHER, null, null, name, argc, line);
    }

    /** "a.b.C" for a chain of plain names, else null. */
    static String dotted(Expression e) {
        if (e instanceof NameExpr n) return n.getNameAsString();
        if (e instanceof FieldAccessExpr f) {
            String scope = dotted(f.getScope());
            return scope == null ? null : scope + "." + f.getNameAsString();
        }
        return null;
    }

    private static Optional<EnvRead> getenv(MethodCallExpr m, boolean staticGetenv) {
        if (!m.getNameAsString().equals("getenv") || m.getArguments().size() != 1) return Optional.empty();
        boolean system = m.getScope().map(sc -> {
            String d = dotted(sc);
            return "System".equals(d) || SYSTEM.equals(d);
        }).orElse(staticGetenv);
        if (!system || !(m.getArgument(0) instanceof StringLiteralExpr lit)) return Optional.empty();
        String name = lit.asString();
        return Placeholders.ENV_NAME.matcher(name).matches() ? Optional.of(new EnvRead(name, line(m))) : Optional.empty();
    }

    /** [SEC] Only env-style placeholder names leave this method; defaults and literal text never do. */
    private static ValueRef value(NodeList<AnnotationExpr> annotations) {
        for (AnnotationExpr a : annotations) {
            String n = a.getNameAsString();
            if (!n.equals(VALUE[0]) && !n.equals(VALUE[1])) continue;
            Expression v = null;
            if (a instanceof SingleMemberAnnotationExpr sm) v = sm.getMemberValue();
            if (a instanceof NormalAnnotationExpr na) {
                for (MemberValuePair p : na.getPairs()) if (p.getNameAsString().equals("value")) v = p.getValue();
            }
            if (!(v instanceof StringLiteralExpr lit) || lit.asString().contains("#{")) return null;
            List<String> names = new ArrayList<>();
            for (Placeholders.Placeholder p : Placeholders.parse(lit.asString()).placeholders()) {
                if (p.envStyle() && !names.contains(p.name())) names.add(p.name());
            }
            return names.isEmpty() ? null : new ValueRef(names, line(a));
        }
        return null;
    }

    /** The type as written without type arguments; arrays keep "[]"; var -> "var"; others "?". */
    static String erase(Type t) {
        if (t.isClassOrInterfaceType()) return t.asClassOrInterfaceType().getNameWithScope();
        if (t.isArrayType()) return erase(t.asArrayType().getComponentType()) + "[]";
        if (t.isPrimitiveType()) return t.asPrimitiveType().asString();
        if (t.isVarType()) return VAR;
        return UNKNOWN;
    }

    static int line(Node n) {
        return n.getBegin().map(p -> Math.max(1, p.line)).orElse(1);
    }
}
