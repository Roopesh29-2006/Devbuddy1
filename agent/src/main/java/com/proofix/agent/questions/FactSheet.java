package com.proofix.agent.questions;

import com.proofix.agent.evidence.Ledger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What code measured about one page. {@code page}: the page as the person knows it, never sent; {@code name}: the name the
 * AI gets ({@link SafeNames}).
 */
public record FactSheet(String id, String page, String name, List<Fact> facts) {

    public FactSheet {
        facts = List.copyOf(facts);
    }

    Fact fact(String id) {
        return facts.stream().filter(f -> f.id().equals(id)).findFirst().orElse(null);
    }

    /** [SEC] Everything the AI gets about this page. */
    Map<String, Object> json() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("page", id);
        m.put("name", name);
        if (!facts.isEmpty()) m.put("facts", facts.stream().map(Fact::json).toList());
        return m;
    }

    Ledger ledger() {
        Ledger l = new Ledger();
        for (Fact f : facts) f.into(l);
        if (facts.stream().anyMatch(f -> f.kind() == Fact.Kind.TIME && f.measured())) for (int u : FactCollector.USERS) l.add("users", u);
        return l;
    }

    /** The same page without its facts, to compare the questions. */
    FactSheet nameOnly() {
        return new FactSheet(id, page, name, List.of());
    }
}
