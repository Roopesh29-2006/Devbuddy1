package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Checker.Reading;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Each kind of rule on a database that keeps it and one that breaks it. */
class RulesTest {

    private static final String RULES = """
            rules:
              - {name: stock, kind: never_negative, table: stock, value: "have - reserved"}
              - {name: voucher, kind: used_once, table: used, key: voucher_id}
              - {name: accounts, kind: unique, table: person, columns: [email], where: {active: true}}
              - {name: totals, kind: sum, table: sale, total: "total - shipping", parts: {table: line, key: sale_id, value: price}}
            """;

    @TempDir
    Path dir;
    private Path db;

    @BeforeEach
    void database() throws Exception {
        db = dir.resolve("a.db");
        run("CREATE TABLE stock(id INTEGER PRIMARY KEY, have INTEGER, reserved INTEGER)", "INSERT INTO stock VALUES (1, 5, NULL), (2, 3, 3)",
                "CREATE TABLE used(id INTEGER PRIMARY KEY, voucher_id INTEGER)", "INSERT INTO used(voucher_id) VALUES (1), (2), (NULL), (NULL)",
                "CREATE TABLE person(id INTEGER PRIMARY KEY, email TEXT, active INTEGER)", "INSERT INTO person(email, active) VALUES ('canary@example.invalid', 1), ('canary@example.invalid', 0)",
                "CREATE TABLE sale(id INTEGER PRIMARY KEY, total DECIMAL, shipping DECIMAL)", "INSERT INTO sale VALUES (1, 10.3, 0.1), (2, 0, 0)",
                "CREATE TABLE line(sale_id INTEGER, price DECIMAL)", "INSERT INTO line VALUES (1, 0.1), (1, 0.2), (1, 9.9)");
    }

    private void run(String... all) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement s = c.createStatement()) {
            for (String sql : all) s.execute(sql);
        }
    }

    private Map<String, Reading> look() throws Exception {
        Rules rules = Rules.parse(RULES);
        rules.fits(List.of(db));
        return rules.look(List.of(db));
    }

    @Test
    void aGoodStateBreaksNothing() throws Exception {
        look().forEach((name, r) -> assertEquals(0, r.broken(), name + r));
        assertEquals(List.of("0", "5"), look().get("stock").values());
        assertFalse(look().toString().contains("canary"), "a value of a key is never kept");
    }

    @Test
    void everyKindSeesItsOwnBreak() throws Exception {
        run("UPDATE stock SET reserved = 4 WHERE id = 2");
        assertEquals(1, look().get("stock").broken());
        assertEquals(0, look().get("voucher").broken());
        run("INSERT INTO used(voucher_id) VALUES (2)");
        assertEquals(1, look().get("voucher").broken());
        run("INSERT INTO person(email, active) VALUES ('canary@example.invalid', 1)");
        assertEquals(1, look().get("accounts").broken());
        run("DELETE FROM line WHERE price = 0.2");
        assertEquals(1, look().get("totals").broken());
    }

    private static void refused(String text, String words) {
        Rules.Unusable e = assertThrows(Rules.Unusable.class, () -> Rules.parse(text));
        assertTrue(e.getMessage().contains(words), e.getMessage());
    }

    @Test
    void sqlAndTyposAreRefused() throws Exception {
        refused("rules: []", "list named");
        refused("rules:\n  - {name: a, kind: never_negative, table: stock, value: \"have; DROP TABLE stock\"}", "a value is a column");
        refused("rules:\n  - {name: a, kind: never_negative, table: stock, value: \"have reserved\"}", "a value is a column");
        refused("rules:\n  - {name: a, kind: unique, table: \"a b\", columns: x}", "plain name");
        refused("rules:\n  - {name: a, kind: other, table: a}", "kind must be");
        refused("rules:\n  - {name: a, kind: unique, table: a, columns: x, colour: y}", "unknown word");
        refused("rules: !!java.net.URL [\"http://127.0.0.1\"]", "not valid YAML");
        Rules other = Rules.parse("rules:\n  - {name: a, kind: unique, table: person, columns: mail}");
        assertTrue(assertThrows(Rules.Unusable.class, () -> other.fits(List.of(db))).getMessage().contains("has no column mail"));
        Rules none = Rules.parse("rules:\n  - {name: a, kind: unique, table: people, columns: mail}");
        assertTrue(assertThrows(Rules.Unusable.class, () -> none.fits(List.of(db))).getMessage().contains("no table people"));
    }
}
