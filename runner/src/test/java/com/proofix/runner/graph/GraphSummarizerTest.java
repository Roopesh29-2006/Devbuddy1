package com.proofix.runner.graph;

import com.proofix.runner.graph.GraphSummary.Call;
import com.proofix.runner.graph.GraphSummary.Kind;
import com.proofix.runner.graph.GraphSummary.MethodInfo;
import com.proofix.runner.graph.GraphSummary.Recv;
import com.proofix.runner.graph.GraphSummary.TypeInfo;
import com.proofix.runner.source.SafeJavaParser;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphSummarizerTest {

    static GraphSummary summarize(String src) {
        SafeJavaParser.Outcome o = new SafeJavaParser().parse(src.getBytes(StandardCharsets.UTF_8));
        return GraphSummarizer.summarize(((SafeJavaParser.Parsed) o).unit());
    }

    static TypeInfo type(GraphSummary s, String fqn) {
        return s.types().stream().filter(t -> t.fqn().equals(fqn)).findFirst().orElseThrow();
    }

    static MethodInfo method(TypeInfo t, String name) {
        return t.methods().stream().filter(m -> m.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void typesSupertypesAndNesting() {
        GraphSummary s = summarize("""
                package a.b;
                import java.util.List;
                import x.y.*;
                public abstract class Base<T> extends Parent<T> implements Api, x.Other<T> {
                    interface Inner extends Api {}
                    enum E implements Api { ONE }
                    record R(String name, java.util.List<String> tags) {}
                }
                """);
        assertEquals("a.b", s.packageName());
        assertEquals("java.util.List", s.imports().get("List"));
        assertEquals(List.of("x.y"), s.wildcardImports());
        TypeInfo base = type(s, "a.b.Base");
        assertEquals(Kind.CLASS, base.kind());
        assertTrue(base.isAbstract());
        assertTrue(base.polymorphic());
        assertEquals(List.of("Parent", "Api", "x.Other"), base.supertypes().stream().map(GraphSummary.SuperRef::name).toList());
        assertTrue(base.supertypes().get(0).extendsClause());
        assertFalse(base.supertypes().get(1).extendsClause());
        assertEquals(4, base.line());
        assertEquals(List.of("Inner", "E", "R"), base.memberTypes());
        assertEquals(Kind.INTERFACE, type(s, "a.b.Base.Inner").kind());
        assertEquals("a.b.Base", type(s, "a.b.Base.Inner").outer());
        assertEquals(Kind.ENUM, type(s, "a.b.Base.E").kind());
        TypeInfo r = type(s, "a.b.Base.R");
        assertEquals(Kind.RECORD, r.kind());
        assertEquals(List.of("String", "java.util.List"), r.fields().stream().map(GraphSummary.FieldInfo::type).toList());
    }

    @Test
    void receiversAreClassifiedWithJavaScoping() {
        GraphSummary s = summarize("""
                class S {
                    private Repo repo;
                    private Other shadowed;
                    void run(Svc svc, int n) {
                        helper();
                        this.helper();
                        super.toString();
                        repo.find(1, 2);
                        this.repo.find(1);
                        svc.go();
                        Util.make();
                        com.x.Util.make();
                        Local l = new Local();
                        l.use();
                        var v = repo;
                        v.find();
                        repo.list().get(0);
                        Repo shadowed = null;
                        shadowed.find();
                        items.forEach(it -> it.touch());
                        items.forEach((Item it2) -> it2.touch());
                    }
                }
                """);
        List<Call> calls = method(type(s, "S"), "run").calls();
        assertEquals(List.of(Recv.IMPLICIT, Recv.THIS, Recv.SUPER, Recv.NAME, Recv.THIS_FIELD, Recv.LOCAL, Recv.NAME,
                        Recv.QUALIFIED, Recv.LOCAL, Recv.VAR, Recv.OTHER, Recv.NAME, Recv.LOCAL, Recv.NAME, Recv.OTHER,
                        Recv.NAME, Recv.LOCAL),
                calls.stream().map(Call::recv).toList());
        Call find = calls.get(3);
        assertEquals("repo", find.target());
        assertEquals("find", find.name());
        assertEquals(2, find.argc());
        assertEquals(8, find.line());
        assertEquals("Svc", calls.get(5).type());
        assertEquals("com.x.Util", calls.get(7).target());
        assertEquals("Repo", calls.get(12).type(), "a local hides the field of the same name");
        assertEquals("Item", calls.get(16).type(), "a typed lambda parameter is a local");
    }

    @Test
    void callsInAnonymousAndLocalClassesAreNotRecorded() {
        GraphSummary s = summarize("""
                class S {
                    void run() {
                        Runnable r = new Runnable() { public void run() { hidden(); } };
                        class L { void x() { alsoHidden(); } }
                        seen(new Thing(arg()));
                    }
                }
                """);
        assertEquals(List.of("seen", "arg"), method(type(s, "S"), "run").calls().stream().map(Call::name).toList());
    }

    @Test
    void methodsKeepParameterTypesBodiesAndLines() {
        GraphSummary s = summarize("""
                interface Api {
                    void a(String s, java.util.Map<String, Integer> m);
                    default int b() { return 1; }
                    static void c(String... xs) {}
                }
                """);
        TypeInfo api = type(s, "Api");
        MethodInfo a = method(api, "a");
        assertEquals(List.of("String", "java.util.Map"), a.paramTypes());
        assertFalse(a.hasBody());
        assertEquals(2, a.line());
        assertTrue(method(api, "b").hasBody());
        MethodInfo c = method(api, "c");
        assertTrue(c.varargs());
        assertTrue(c.isStatic());
        assertEquals(List.of("String..."), c.paramTypes());
        assertTrue(c.accepts(0));
        assertTrue(c.accepts(3));
        assertTrue(a.accepts(2));
        assertFalse(a.accepts(1));
    }

    @Test
    void valueNamesOnFieldsAndConstructorParametersWithoutDefaults() {
        GraphSummary s = summarize("""
                import org.springframework.beans.factory.annotation.Value;
                class P {
                    @Value("${STRIPE_KEY:sk_default_canary_value}") private String key;
                    @org.springframework.beans.factory.annotation.Value("${spring.x}") private String prop;
                    @Value("#{systemProperties['X']}") private String spel;
                    private final String region;
                    private final String url;
                    P(@Value("${REGION}") String region, @Value("${API_URL}") String u) {
                        this.region = region;
                        url = u;
                    }
                    void pay() {
                        use(key);
                        use(this.region);
                        String url = "shadow";
                        use(url);
                    }
                }
                """);
        TypeInfo p = type(s, "P");
        assertEquals(List.of("STRIPE_KEY"), p.fields().get(0).values().get(0).names());
        assertEquals(3, p.fields().get(0).values().get(0).line());
        assertEquals(List.of(), p.fields().get(1).values(), "dotted names are properties, not env vars");
        assertEquals(List.of(), p.fields().get(2).values(), "SpEL is skipped");
        assertEquals(List.of("REGION"), p.fields().get(3).values().get(0).names());
        assertEquals(List.of("API_URL"), p.fields().get(4).values().get(0).names());
        List<String> reads = method(p, "pay").fieldReads().stream().map(r -> r.field() + "@" + r.line()).toList();
        assertEquals(List.of("key@13", "region@14"), reads, "the local url hides the field");
        assertFalse(s.toString().contains("sk_default_canary_value"), "a @Value default never leaves the parser");
    }

    @Test
    void getenvLiteralNamesOnly() {
        GraphSummary s = summarize("""
                import static java.lang.System.getenv;
                class G {
                    void a() { System.getenv("DB_URL"); getenv("REDIS_HOST"); System.getenv(name()); System.getenv("lower"); }
                }
                """);
        assertEquals(List.of("DB_URL", "REDIS_HOST"),
                method(type(s, "G"), "a").getenvs().stream().map(GraphSummary.EnvRead::name).toList());
    }

    @Test
    void noStringLiteralReachesTheSummary() {
        GraphSummary s = summarize("""
                class C {
                    static final String GREETING = "literal-canary-123";
                    void a() { call("literal-canary-456"); }
                }
                """);
        assertFalse(s.toString().contains("literal-canary"));
    }
}
