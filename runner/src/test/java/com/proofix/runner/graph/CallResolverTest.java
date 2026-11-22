package com.proofix.runner.graph;

import com.proofix.runner.graph.CallResolver.Outcome;
import com.proofix.runner.graph.CallResolver.Target;
import com.proofix.runner.graph.CallResolver.ToLibrary;
import com.proofix.runner.graph.CallResolver.ToUser;
import com.proofix.runner.graph.CallResolver.Unresolved;
import com.proofix.runner.graph.GraphSummary.Call;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

class CallResolverTest {

    private final List<SourceUnit> units = new ArrayList<>();

    private void src(String path, String text) {
        units.add(new SourceUnit(path, "sha-" + path, "api", ".", GraphSummarizerTest.summarize(text)));
    }

    /** Resolves every call of {@code fqn.method}, in source order. */
    private List<Outcome> calls(String fqn, String method) {
        TypeIndex index = new TypeIndex(units);
        CallResolver r = new CallResolver(index);
        TypeIndex.Entry e = index.get(fqn);
        List<Outcome> out = new ArrayList<>();
        for (Call c : GraphSummarizerTest.method(e.type(), method).calls()) out.add(r.resolve(e, c));
        return out;
    }

    private static List<String> targets(Outcome o) {
        return assertInstanceOf(ToUser.class, o).targets().stream()
                .map(t -> t.owner().fqn() + "." + t.name() + " " + t.certainty() + " " + t.rule()).toList();
    }

    @Test
    void fieldOfConcreteClassIsCertain() {
        src("A.java", "package p; class A { private B b; A(B b) { this.b = b; } void run() { b.go(); this.b.go(); } }");
        src("B.java", "package p; class B { void go() {} }");
        List<Outcome> o = calls("p.A", "run");
        assertEquals(List.of("p.B.go CERTAIN call-field"), targets(o.get(0)));
        assertEquals(List.of("p.B.go CERTAIN call-field"), targets(o.get(1)));
    }

    @Test
    void interfaceWithTwoImplementationsGivesPossibleEdges() {
        src("S.java", "package p; class S { private Gateway gateway; void pay() { gateway.charge(1); } }");
        src("Gateway.java", "package p; interface Gateway { void charge(int amount); }");
        src("Stripe.java", "package p;\nclass StripeGateway\n    implements Gateway { public void charge(int a) {} }");
        src("Noop.java", "package p; class NoopGateway implements Gateway { public void charge(int a) {} }");
        Outcome o = calls("p.S", "pay").get(0);
        assertEquals(List.of("p.NoopGateway.charge POSSIBLE call-implementation",
                "p.StripeGateway.charge POSSIBLE call-implementation"), targets(o));
        Target stripe = ((ToUser) o).targets().get(1);
        assertEquals("p.StripeGateway", stripe.implementation().fqn());
        assertEquals(3, stripe.implementationRef().line(), "the implements clause is cited");
    }

    @Test
    void implementationsAreFoundTransitivelyAndThroughAbstractClasses() {
        src("S.java", "package p; class S { Api api; void run() { api.work(); } }");
        src("Api.java", "package p; interface Api { void work(); }");
        src("Sub.java", "package p; interface SubApi extends Api {}");
        src("Base.java", "package p; abstract class Base implements SubApi { public void work() {} }");
        src("Impl.java", "package p; class Impl extends Base {}");
        src("Other.java", "package p; class Other implements SubApi { public void work() {} }");
        assertEquals(List.of("p.Base.work POSSIBLE call-implementation", "p.Other.work POSSIBLE call-implementation"),
                targets(calls("p.S", "run").get(0)));
    }

    @Test
    void defaultMethodAndConcreteAbstractClassMethodAreCertain() {
        src("S.java", "package p; class S { Api api; Base base; void run() { api.helper(); base.done(); base.todo(); } }");
        src("Api.java", "package p; interface Api { default void helper() {} }");
        src("Base.java", "package p; abstract class Base { void done() {} abstract void todo(); }");
        src("Impl.java", "package p; class Impl extends Base { void todo() {} }");
        List<Outcome> o = calls("p.S", "run");
        assertEquals(List.of("p.Api.helper CERTAIN call-field"), targets(o.get(0)));
        assertEquals(List.of("p.Base.done CERTAIN call-field"), targets(o.get(1)));
        assertEquals(List.of("p.Impl.todo POSSIBLE call-implementation"), targets(o.get(2)));
    }

    @Test
    void interfaceWithoutImplementationIsUnresolved() {
        src("S.java", "package p; class S { Api api; void run() { api.work(); } }");
        src("Api.java", "package p; interface Api { void work(); }");
        assertInstanceOf(Unresolved.class, calls("p.S", "run").get(0));
    }

    @Test
    void overloadsWithTheSameArgumentCountArePossible() {
        src("S.java", "package p; class S { Svc svc; void run() { svc.find(1); svc.find(1, 2); svc.find(); } }");
        src("Svc.java", "package p; class Svc { void find(long id) {} void find(String name) {} void find(int a, int b) {} }");
        List<Outcome> o = calls("p.S", "run");
        assertEquals(List.of("p.Svc.find POSSIBLE call-overload", "p.Svc.find POSSIBLE call-overload"), targets(o.get(0)));
        assertEquals(List.of("p.Svc.find CERTAIN call-field"), targets(o.get(1)));
        assertInstanceOf(Unresolved.class, o.get(2), "no overload takes zero arguments");
    }

    @Test
    void varargsMatchByMinimumCount() {
        src("S.java", "package p; class S { Svc svc; void run() { svc.log(\"a\"); svc.log(\"a\", 1, 2); } }");
        src("Svc.java", "package p; class Svc { void log(String f, Object... args) {} }");
        List<Outcome> o = calls("p.S", "run");
        assertEquals(1, targets(o.get(0)).size());
        assertEquals(1, targets(o.get(1)).size());
    }

    @Test
    void localsParametersStaticAndQualifiedReceivers() {
        src("S.java", """
                package p;
                import q.Util;
                class S {
                    void run(B param) {
                        param.go();
                        B local = make();
                        local.go();
                        Util.help();
                        q.Util.help();
                        var v = local;
                        v.go();
                        unknownName.go();
                    }
                    B make() { return null; }
                }
                """);
        src("B.java", "package p; class B { void go() {} }");
        src("Util.java", "package q; public class Util { public static void help() {} }");
        List<Outcome> o = calls("p.S", "run");
        assertEquals(List.of("p.B.go CERTAIN call-local"), targets(o.get(0)));
        assertEquals(List.of("p.S.make CERTAIN call-implicit"), targets(o.get(1)));
        assertEquals(List.of("p.B.go CERTAIN call-local"), targets(o.get(2)));
        assertEquals(List.of("q.Util.help CERTAIN call-static"), targets(o.get(3)));
        assertEquals(List.of("q.Util.help CERTAIN call-static"), targets(o.get(4)));
        assertEquals("receiver declared with var", ((Unresolved) o.get(5)).why());
        assertInstanceOf(Unresolved.class, o.get(6));
    }

    @Test
    void implicitCallsReachSuperclassesAndEnclosingClasses() {
        src("A.java", "package p; class A extends Base { void run() { inherited(); } class Inner { void x() { run(); } } }");
        src("Base.java", "package p; class Base { void inherited() {} }");
        assertEquals(List.of("p.Base.inherited CERTAIN call-implicit"), targets(calls("p.A", "run").get(0)));
        assertEquals(List.of("p.A.run CERTAIN call-implicit"), targets(calls("p.A.Inner", "x").get(0)));
    }

    @Test
    void superCallIsNonVirtual() {
        src("A.java", "package p; class A extends Base { void work() { super.work(); } }");
        src("Base.java", "package p; abstract class Base { void work() {} }");
        assertEquals(List.of("p.Base.work CERTAIN call-super"), targets(calls("p.A", "work").get(0)));
    }

    @Test
    void repositoriesAreImplementedBySpring() {
        src("S.java", "package p; class S { OrderRepository repo; void run() { repo.findById(1L); repo.findByStatus(\"x\"); repo.save(o); } }");
        src("OrderRepository.java", """
                package p;
                import org.springframework.data.jpa.repository.JpaRepository;
                public interface OrderRepository
                        extends JpaRepository<Order, Long> {
                    java.util.List<Order> findByStatus(String status);
                }
                """);
        List<Outcome> o = calls("p.S", "run");
        assertEquals(List.of("p.OrderRepository.findById CERTAIN call-repository"), targets(o.get(0)));
        assertNull(((ToUser) o.get(0)).targets().get(0).method(), "inherited: synthetic");
        assertEquals(List.of("p.OrderRepository.findByStatus CERTAIN call-repository"), targets(o.get(1)));
        assertEquals(List.of("p.OrderRepository.save CERTAIN call-repository"), targets(o.get(2)));
        TypeIndex index = new TypeIndex(units);
        CallResolver.Repository repo = new CallResolver(index).repository(index.get("p.OrderRepository"));
        assertEquals(GraphRules.RepoFamily.RELATIONAL, repo.family());
        assertEquals(4, repo.ref().line());
    }

    @Test
    void repositoryThroughAUserBaseInterfaceAndMongo() {
        src("Base.java", "package p; import org.springframework.data.repository.CrudRepository; interface BaseRepo<T> extends CrudRepository<T, Long> {}");
        src("R.java", "package p; interface ItemRepo extends BaseRepo<Item> {}");
        src("M.java", "package p; import org.springframework.data.mongodb.repository.MongoRepository; interface DocRepo extends MongoRepository<Doc, String> {}");
        src("N.java", "package p; import com.other.JpaRepository; interface NotRepo extends JpaRepository<X, Long> {}");
        TypeIndex index = new TypeIndex(units);
        CallResolver r = new CallResolver(index);
        assertEquals(GraphRules.RepoFamily.RELATIONAL, r.repository(index.get("p.ItemRepo")).family());
        assertEquals("p.BaseRepo", r.repository(index.get("p.ItemRepo")).declaring().fqn());
        assertEquals(GraphRules.RepoFamily.MONGODB, r.repository(index.get("p.DocRepo")).family());
        assertNull(r.repository(index.get("p.NotRepo")), "a JpaRepository outside Spring Data is not a repository");
    }

    @Test
    void libraryReceiversCarryTheirResolvedTypeForTheRuleTable() {
        src("S.java", """
                package p;
                import org.springframework.data.redis.core.RedisTemplate;
                import com.stripe.model.PaymentIntent;
                import com.stripe.param.*;
                class S {
                    private RedisTemplate<String, Object> redis;
                    void run() {
                        redis.opsForValue();
                        PaymentIntent.create(null);
                        PaymentIntentCreateParams.builder();
                        com.stripe.Stripe.setAppInfo("x");
                        java.util.List.of();
                    }
                }
                """);
        List<Outcome> o = calls("p.S", "run");
        assertEquals("REDIS", rule(o.get(0)));
        assertEquals("STRIPE", rule(o.get(1)));
        assertEquals("STRIPE", rule(o.get(2)), "single on-demand import");
        assertEquals("STRIPE", rule(o.get(3)), "fully qualified");
        assertNull(rule(o.get(4)), "ordinary library call: no rule, no edge");
    }

    @Test
    void userClassShadowsALibraryName() {
        src("S.java", "package p; class S { RestTemplate rt; void run() { rt.call(); } }");
        src("RestTemplate.java", "package p; class RestTemplate { void call() {} }");
        assertEquals(List.of("p.RestTemplate.call CERTAIN call-field"), targets(calls("p.S", "run").get(0)));
    }

    @Test
    void ruleTableMatching() {
        assertEquals("HTTP_OUT", GraphRules.library("WebClient", null).kind());
        assertEquals("HTTP_OUT", GraphRules.library("WebClient", "org.springframework.web.reactive.function.client.WebClient").kind());
        assertNull(GraphRules.library("WebClient", "com.other.WebClient"));
        assertNull(GraphRules.library("PaymentIntent", null), "Stripe types need a com.stripe name");
        assertEquals("KAFKA", GraphRules.library("KafkaTemplate", null).kind());
        assertEquals("RABBITMQ", GraphRules.library("RabbitTemplate", null).kind());
    }

    private static String rule(Outcome o) {
        TypeIndex.Resolved t = assertInstanceOf(ToLibrary.class, o).type();
        GraphRules.LibraryRule r = GraphRules.library(t.simple(), t.fqn());
        return r == null ? null : r.kind();
    }
}
