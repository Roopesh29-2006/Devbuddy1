package com.proofix.runner.graph;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** DATA: the rule tables of the code graph. Code walks these tables; it never branches on names. */
public final class GraphRules {
    private GraphRules() {}

    /** Store family a Spring Data repository base type stands for. */
    public enum RepoFamily { RELATIONAL, MONGODB }

    private static final String DATA = "org.springframework.data.";

    /** Spring Data repository base type (simple name) -> family. Fully qualified names must be below DATA. */
    public static final Map<String, RepoFamily> REPOSITORIES = Map.of(
            "JpaRepository", RepoFamily.RELATIONAL,
            "CrudRepository", RepoFamily.RELATIONAL,
            "ListCrudRepository", RepoFamily.RELATIONAL,
            "PagingAndSortingRepository", RepoFamily.RELATIONAL,
            "MongoRepository", RepoFamily.MONGODB);

    /** Service kinds (from the service facts) that a RELATIONAL repository can use. */
    public static final Set<String> RELATIONAL_KINDS = Set.of("POSTGRESQL", "MYSQL", "MARIADB", "H2");

    /** Service kinds that are Datastore nodes; every other kind is an ExternalService node. */
    public static final Set<String> DATASTORE_KINDS = Set.of("POSTGRESQL", "MYSQL", "MARIADB", "H2", "MONGODB", "REDIS");

    /**
     * A library receiver rule: a type whose simple name is in {@code simpleNames} (and, when its fully
     * qualified name is known, equals {@code packageName + "." + simple}), or any type below
     * {@code packagePrefix} (fully qualified name required).
     */
    public record LibraryRule(String kind, String packageName, List<String> simpleNames, String packagePrefix,
                              String rule) {}

    public static final List<LibraryRule> LIBRARIES = List.of(
            new LibraryRule("REDIS", "org.springframework.data.redis.core",
                    List.of("RedisTemplate", "StringRedisTemplate", "ReactiveRedisTemplate"), null, "redis-template"),
            new LibraryRule("STRIPE", null, List.of(), "com.stripe.", "stripe-sdk"),
            new LibraryRule("KAFKA", "org.springframework.kafka.core", List.of("KafkaTemplate"), null, "kafka-template"),
            new LibraryRule("RABBITMQ", "org.springframework.amqp.rabbit.core", List.of("RabbitTemplate"), null,
                    "rabbit-template"),
            new LibraryRule("HTTP_OUT", "org.springframework.web.client", List.of("RestTemplate", "RestClient"), null,
                    "http-client"),
            new LibraryRule("HTTP_OUT", "org.springframework.web.reactive.function.client", List.of("WebClient"), null,
                    "http-client"));

    /**
     * Source text that means calls the graph cannot see (async, events, scheduling, AOP,
     * reflection): the file gets GRAPH_NOT_COVERED and the graph is incomplete.
     */
    public static final List<String> NOT_COVERED_TOKENS = List.of(
            "@Async", "@EventListener", "@TransactionalEventListener", "ApplicationEventPublisher", "@Scheduled",
            "@Aspect", "java.lang.reflect", "Method.invoke", ".invoke(");

    /** The repository family of an external supertype, or null. {@code fqn} may be null (unknown). */
    public static RepoFamily repository(String simple, String fqn) {
        RepoFamily f = REPOSITORIES.get(simple);
        if (f == null) return null;
        return fqn == null || fqn.startsWith(DATA) ? f : null;
    }

    /** The rule an external receiver type matches, or null. {@code fqn} may be null (unknown). */
    public static LibraryRule library(String simple, String fqn) {
        for (LibraryRule r : LIBRARIES) {
            if (r.packagePrefix() != null) {
                if (fqn != null && fqn.startsWith(r.packagePrefix())) return r;
            } else if (r.simpleNames().contains(simple) && (fqn == null || fqn.equals(r.packageName() + "." + simple))) {
                return r;
            }
        }
        return null;
    }
}
