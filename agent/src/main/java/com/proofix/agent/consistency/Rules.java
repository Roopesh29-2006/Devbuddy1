package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Checker.Reading;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The integrity rules of a rules file, and what each sees in a SQLite or PostgreSQL database. The file names tables and columns, never
 * SQL: a name is used only when the database has it.
 *
 * <pre>
 * rules:
 *   - {name: ..., kind: never_negative, table: t, value: "a - b"}
 *   - {name: ..., kind: used_once, table: t, key: [token]}          at most one row for each key
 *   - {name: ..., kind: unique, table: t, columns: [email]}         no two rows with the same value
 *   - {name: ..., kind: sum, table: t, total: "x - y", parts: {table: p, key: t_id, value: "amount"}}
 *   - {name: ..., kind: basket, table: b, where: {status: Open}, owner: owner_id,       which products, how many of each, how many baskets;
 *      lines: {table: l, key: basket_id, product: product_id, count: quantity}}         owner may be left out; else one open basket for each owner
 *   - {name: ..., kind: value, table: t, columns: [note]}           no change of a column of any type is lost; a row that was there
 *                                                                  before is known by its key, a new one by its content
 * ignore: [t.changed_by]                                           columns that need no rule; the report shows them
 * </pre>
 * Every kind may have {@code where: {column: value}}, and {@code harm: money}, stock, lost data or other: which tests come first.
 */
public final class Rules {

    enum Kind { NEVER_NEGATIVE, USED_ONCE, UNIQUE, SUM, BASKET, VALUE }

    record Rule(String name, Kind kind, String table, String value, List<String> key, String partsTable, String partsKey, String partsValue,
                Map<String, Object> where) {}

    /** What a broken rule costs, the worst first. */
    enum Harm {
        MONEY("money"), STOCK("stock"), LOST("lost data"), OTHER("other");

        final String words;

        Harm(String words) {
            this.words = words;
        }

        /** When the file doesn't say. */
        static Harm of(Kind k) {
            return switch (k) {
                case SUM -> MONEY;
                case NEVER_NEGATIVE -> STOCK;
                case BASKET, VALUE -> LOST;
                case USED_ONCE, UNIQUE -> OTHER;
            };
        }
    }

    /** Why a rules file can't be used; safe to show. */
    public static final class Unusable extends Exception {
        Unusable(String why) {
            super(why);
        }
    }

    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern VALUE = Pattern.compile("\\s*([+-]?)\\s*([A-Za-z_][A-Za-z0-9_]*)");
    private static final Set<String> KEYS = Set.of("name", "kind", "table", "value", "key", "columns", "total", "parts", "where", "owner", "lines", "harm");
    private static final int MONEY = 4;
    /** Between the key of a row and its content, in what a value rule sees. */
    static final String ROW = "|";

    private final List<Rule> all;
    private final List<String> ignored;
    private final Map<String, Harm> harms;

    private Rules(List<Rule> all, List<String> ignored, Map<String, Harm> harms) {
        this.harms = Map.copyOf(harms);
        this.all = List.copyOf(all);
        this.ignored = List.copyOf(ignored);
    }

    /** Only these rules, with the columns to ignore that are in {@code columns}; null when no rule is left. */
    Rules only(Set<String> names, Set<String> columns) {
        List<Rule> left = all.stream().filter(r -> names.contains(r.name())).toList();
        return left.isEmpty() ? null : new Rules(left, ignored.stream().filter(columns::contains).toList(), harms);
    }

    /** The tables that this rule is about, in small letters. */
    Set<String> tables(String name) {
        Rule r = all.stream().filter(x -> x.name().equals(name)).findFirst().orElseThrow();
        return low(r.partsTable() == null ? List.of(r.table()) : List.of(r.table(), r.partsTable()));
    }

    /** "table.column", as the file says. */
    public List<String> ignored() {
        return ignored;
    }

    public static Rules read(Path file) throws Unusable {
        try {
            return parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new Unusable("the rules file can't be read");
        }
    }

    public static Rules parse(String text) throws Unusable {
        Object top = yaml(text);
        if (!(top instanceof Map<?, ?> m) || !m.containsKey("rules") || !Set.of("rules", "ignore").containsAll(m.keySet()) || !(m.get("rules") instanceof List<?> list) || list.isEmpty()) {
            throw new Unusable("the rules file needs a list named \"rules\", and may have a list named \"ignore\", but nothing else");
        }
        List<Rule> out = new ArrayList<>();
        Map<String, Harm> harms = new LinkedHashMap<>();
        for (Object o : list) {
            int at = out.size() + 1;
            if (!(o instanceof Map<?, ?> r)) throw new Unusable("rule " + at + " is not a list of names and values");
            for (Object k : r.keySet()) if (!KEYS.contains(String.valueOf(k))) throw new Unusable("rule " + at + ": unknown word \"" + k + "\"");
            Kind kind;
            try {
                kind = Kind.valueOf(text(r, "kind", at).toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new Unusable("rule " + at + ": the kind must be never_negative, used_once, unique, sum, basket or value");
            }
            String name = text(r, "name", at);
            if (out.stream().anyMatch(x -> x.name().equals(name))) throw new Unusable("two rules are named \"" + name + "\"");
            String harm = r.get("harm") == null ? Harm.of(kind).words : String.valueOf(r.get("harm"));
            harms.put(name, java.util.Arrays.stream(Harm.values()).filter(h -> h.words.equals(harm)).findFirst()
                    .orElseThrow(() -> new Unusable("rule " + at + ": harm must be money, stock, lost data or other")));
            Map<String, Object> where = new LinkedHashMap<>();
            if (r.get("where") instanceof Map<?, ?> w) for (Map.Entry<?, ?> e : w.entrySet()) where.put(name(e.getKey(), at), e.getValue());
            else if (r.get("where") != null) throw new Unusable("rule " + at + ": where needs columns with values");
            String table = name(r.get("table"), at);
            out.add(switch (kind) {
                case NEVER_NEGATIVE -> new Rule(name, kind, table, value(r.get("value"), at), List.of(), null, null, null, where);
                case USED_ONCE -> new Rule(name, kind, table, null, names(r.get("key"), at), null, null, null, where);
                case UNIQUE, VALUE -> new Rule(name, kind, table, null, names(r.get("columns"), at), null, null, null, where);
                case BASKET -> {
                    if (!(r.get("lines") instanceof Map<?, ?> l) || !l.keySet().equals(Set.of("table", "key", "product", "count"))) {
                        throw new Unusable("rule " + at + ": lines needs table, key, product and count");
                    }
                    yield new Rule(name, kind, table, r.get("owner") == null ? null : name(r.get("owner"), at), List.of(name(l.get("product"), at)), name(l.get("table"), at),
                            name(l.get("key"), at), name(l.get("count"), at), where);
                }
                case SUM -> {
                    if (!(r.get("parts") instanceof Map<?, ?> p) || !p.keySet().equals(Set.of("table", "key", "value"))) {
                        throw new Unusable("rule " + at + ": parts needs table, key and value");
                    }
                    yield new Rule(name, kind, table, value(r.get("total"), at), List.of(), name(p.get("table"), at), name(p.get("key"), at), value(p.get("value"), at), where);
                }
            });
        }
        List<String> ignored = new ArrayList<>();
        if (m.get("ignore") != null) {
            if (!(m.get("ignore") instanceof List<?> l)) throw new Unusable("ignore must be a list such as [table.column]");
            for (Object o : l) {
                if (!(o instanceof String s) || !s.matches(NAME + "\\." + NAME)) throw new Unusable("ignore must be a list such as [table.column]");
                ignored.add(s);
            }
        }
        return new Rules(out, ignored, harms);
    }

    static Object yaml(String text) throws Unusable {
        try {
            LoaderOptions o = new LoaderOptions();
            o.setAllowDuplicateKeys(false);
            return new Yaml(new SafeConstructor(o)).load(text);
        } catch (YAMLException e) {
            throw new Unusable("the file is not valid YAML");
        }
    }

    private static String text(Map<?, ?> r, String key, int at) throws Unusable {
        if (!(r.get(key) instanceof String s) || s.isBlank()) throw new Unusable("rule " + at + " needs a " + key);
        return s.strip();
    }

    private static String name(Object o, int at) throws Unusable {
        if (!(o instanceof String s) || !NAME.matcher(s).matches()) throw new Unusable("rule " + at + ": a table or column name is missing or not a plain name");
        return s;
    }

    private static List<String> names(Object o, int at) throws Unusable {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) for (Object x : l) out.add(name(x, at));
        else out.add(name(o, at));
        if (out.isEmpty()) throw new Unusable("rule " + at + " needs a column");
        return out;
    }

    /** "a - b + c", as it was written; only column names, plus and minus. */
    private static String value(Object o, int at) throws Unusable {
        if (!(o instanceof String s) || columns(s) == null) throw new Unusable("rule " + at + ": a value is a column, or columns with + and -");
        return s;
    }

    /** Column to sign, or null. */
    private static List<String> columns(String value) {
        List<String> out = new ArrayList<>();
        Matcher m = VALUE.matcher(value);
        int end = 0;
        while (end < value.length() && m.find(end) && m.start() == end) {
            if (out.isEmpty() ? false : m.group(1).isEmpty()) return null;
            out.add((m.group(1).equals("-") ? "-" : "+") + m.group(2));
            end = m.end();
        }
        return out.isEmpty() || !value.substring(end).isBlank() ? null : out;
    }

    /** The keys of the rows that every value rule sees now. */
    Map<String, Set<String>> keys(Map<String, Reading> now) {
        Map<String, Set<String>> out = new TreeMap<>();
        for (Rule r : all) if (r.kind() == Kind.VALUE) out.put(r.name(), now.get(r.name()).values().stream().map(v -> v.substring(0, v.indexOf(ROW))).collect(java.util.stream.Collectors.toSet()));
        return out;
    }

    /** A row that is not in {@code before} is known by its content: which number it got depends on who came first. */
    static Map<String, Reading> withoutNewKeys(Map<String, Reading> now, Map<String, Set<String>> before) {
        Map<String, Reading> out = new TreeMap<>(now);
        before.forEach((rule, keys) -> out.computeIfPresent(rule, (n, r) -> new Reading(r.broken(),
                r.values().stream().map(v -> keys.contains(v.substring(0, v.indexOf(ROW))) ? v : v.substring(v.indexOf(ROW))).sorted().toList())));
        return out;
    }

    /** The worst that a rule about one of these tables says; other when none does. */
    Harm harm(Set<String> tables) {
        Set<String> low = low(tables.stream().map(t -> t.replace("\"", "")).toList());
        return all.stream().filter(r -> low.contains(r.table().toLowerCase(Locale.ROOT)) || r.partsTable() != null && low.contains(r.partsTable().toLowerCase(Locale.ROOT)))
                .map(r -> harms.get(r.name())).min(java.util.Comparator.naturalOrder()).orElse(Harm.OTHER);
    }

    /** True when a rule about one of these tables says this harm. */
    boolean harm(Set<String> tables, Harm harm) {
        Set<String> low = low(tables.stream().map(t -> t.replace("\"", "")).toList());
        return all.stream().anyMatch(r -> harms.get(r.name()) == harm && low.contains(r.table().toLowerCase(Locale.ROOT)));
    }

    /** True when one of these tables has something that can run out: a rule says that it never goes below zero. */
    boolean runsOut(Set<String> tables) {
        Set<String> low = low(tables.stream().map(t -> t.replace("\"", "")).toList());
        return all.stream().anyMatch(r -> r.kind() == Kind.NEVER_NEGATIVE && low.contains(r.table().toLowerCase(Locale.ROOT)));
    }

    /** True when a rule about one of these tables binds rows or numbers together, so that two different actions can break it. */
    boolean relates(Set<String> tables) {
        Set<String> low = low(tables.stream().map(t -> t.replace("\"", "")).toList());
        return all.stream().filter(r -> Set.of(Kind.NEVER_NEGATIVE, Kind.SUM, Kind.BASKET).contains(r.kind()))
                .anyMatch(r -> low.contains(r.table().toLowerCase(Locale.ROOT)) || r.partsTable() != null && low.contains(r.partsTable().toLowerCase(Locale.ROOT)));
    }

    /** The rules that say that no two rows have the same value, about one of these tables. */
    List<Rule> unique(Set<String> tables) {
        Set<String> low = low(tables.stream().map(t -> t.replace("\"", "")).toList());
        return all.stream().filter(r -> r.kind() == Kind.UNIQUE && low.contains(r.table().toLowerCase(Locale.ROOT))).toList();
    }

    /** A checksum of the rule as the file has it. */
    String definition(String name) {
        return PostgresReset.sha(all.stream().filter(r -> r.name().equals(name)).findFirst().orElseThrow().toString());
    }

    public List<String> names() {
        return all.stream().map(Rule::name).toList();
    }

    /** Refuses a rule whose table or columns are in none of the databases. */
    public void fits(List<Path> databases) throws Unusable {
        for (Rule r : all) home(r, databases);
        for (String x : ignored) {
            boolean there = false;
            for (Path db : databases) {
                try (Connection c = DatabaseReset.reader(db)) {
                    there |= there(c, x);
                } catch (SQLException e) {
                    throw new Unusable("the copy's database could not be read (" + e.getClass().getSimpleName() + ")");
                }
            }
            if (!there) throw new Unusable("ignore: the database has no column " + x);
        }
    }

    /** As {@link #fits(List)}, for a PostgreSQL database. */
    void fits(Connection c) throws Unusable {
        try {
            for (Rule r : all) if (!fits(c, r)) throw new Unusable("the rule \"" + r.name() + "\": the database has no table " + r.table());
            for (String x : ignored) if (!there(c, x)) throw new Unusable("ignore: the database has no column " + x);
        } catch (SQLException e) {
            throw new Unusable("the copy's database could not be read (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** As {@link #look(List)}, for a PostgreSQL database. */
    Map<String, Reading> look(Connection c) throws Unusable {
        Map<String, Reading> out = new TreeMap<>();
        for (Rule r : all) {
            try {
                out.put(r.name(), look(c, r));
            } catch (SQLException e) {
                throw new Unusable("the rule \"" + r.name() + "\" could not be checked (PostgreSQL error " + e.getSQLState() + ")");
            }
        }
        return out;
    }

    /** What every rule sees now. */
    public Map<String, Reading> look(List<Path> databases) throws Unusable {
        Map<String, Reading> out = new TreeMap<>();
        for (Rule r : all) {
            Path db = home(r, databases);
            try (Connection c = DatabaseReset.reader(db)) {
                out.put(r.name(), look(c, r));
            } catch (SQLException e) {
                throw new Unusable("the rule \"" + r.name() + "\" could not be checked (" + e.getClass().getSimpleName() + ")");
            }
        }
        return out;
    }

    private static Path home(Rule r, List<Path> databases) throws Unusable {
        for (Path db : databases) {
            try (Connection c = DatabaseReset.reader(db)) {
                if (fits(c, r)) return db;
            } catch (SQLException e) {
                throw new Unusable("the copy's database could not be read (" + e.getClass().getSimpleName() + ")");
            }
        }
        throw new Unusable("the rule \"" + r.name() + "\": the database has no table " + r.table());
    }

    /** False: the table is not in this database. */
    private static boolean fits(Connection c, Rule r) throws SQLException, Unusable {
        Set<String> has = has(c, r.table());
        if (has.isEmpty()) return false;
        List<String> needs = new ArrayList<>(r.kind() == Kind.BASKET ? List.of() : r.key());
        needs.addAll(r.where().keySet());
        if (r.value() != null) columns(r.value()).forEach(x -> needs.add(x.substring(1)));
        missing(r, r.table(), needs, has);
        if (r.partsTable() != null) {
            List<String> parts = new ArrayList<>(List.of(r.partsKey()));
            if (r.kind() == Kind.BASKET) parts.addAll(r.key());
            columns(r.partsValue()).forEach(x -> parts.add(x.substring(1)));
            missing(r, r.partsTable(), parts, has(c, r.partsTable()));
            if (primary(c, r.table()) == null) throw new Unusable("the rule \"" + r.name() + "\": the table " + r.table() + " has no single primary key");
        }
        return true;
    }

    private static boolean there(Connection c, String column) throws SQLException {
        int dot = column.indexOf('.');
        return has(c, column.substring(0, dot)).contains(column.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /** Which columns a rule compares by value, and in which rows ({@code rows}: a condition with {@code values}, or null for all). */
    record Watch(String table, Set<String> columns, String rows, List<Object> values) {}

    /** A rule that only counts rows, or sees only the difference of two columns, doesn't watch the value of any. */
    List<Watch> watches(Connection c) throws SQLException {
        List<Watch> out = new ArrayList<>();
        for (Rule r : all) {
            List<Object> values = new ArrayList<>();
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, Object> e : r.where().entrySet()) {
                parts.add("\"" + e.getKey() + (e.getValue() == null ? "\" IS NULL" : "\" = ?"));
                if (e.getValue() != null) values.add(e.getValue());
            }
            String rows = parts.isEmpty() ? null : String.join(" AND ", parts);
            if (r.kind() == Kind.VALUE) out.add(new Watch(r.table(), low(r.key()), rows, values));
            if (r.kind() == Kind.NEVER_NEGATIVE || r.kind() == Kind.SUM) out.add(new Watch(r.table(), single(r.value()), rows, values));
            if (r.partsTable() == null || has(c, r.table()).isEmpty()) continue;
            Set<String> of = new java.util.HashSet<>(single(r.partsValue()));
            if (r.kind() == Kind.BASKET) of.addAll(low(r.key()));
            of.add(r.partsKey().toLowerCase(Locale.ROOT));
            out.add(new Watch(r.partsTable(), of, rows == null ? null : "\"" + r.partsKey() + "\" IN (SELECT \"" + primary(c, r.table()) + "\" FROM \"" + r.table() + "\" WHERE " + rows + ")", values));
        }
        return out;
    }

    private static Set<String> low(List<String> names) {
        return names.stream().map(n -> n.toLowerCase(Locale.ROOT)).collect(java.util.stream.Collectors.toSet());
    }

    private static Set<String> single(String value) {
        List<String> all = columns(value);
        return all.size() == 1 ? Set.of(all.get(0).substring(1).toLowerCase(Locale.ROOT)) : Set.of();
    }

    static void set(PreparedStatement q, int at, Object v) throws SQLException {
        if (postgres(q.getConnection())) q.setObject(at, v.toString(), java.sql.Types.OTHER); // it takes the column's type
        else q.setObject(at, v instanceof Boolean b ? (Object) (b ? 1 : 0) : v);
    }

    static boolean postgres(Connection c) {
        return c instanceof org.postgresql.PGConnection;
    }

    private static void missing(Rule r, String table, List<String> needs, Set<String> has) throws Unusable {
        for (String n : needs) if (!has.contains(n.toLowerCase(Locale.ROOT))) throw new Unusable("the rule \"" + r.name() + "\": the table " + table + " has no column " + n);
    }

    private static Set<String> has(Connection c, String table) throws SQLException {
        Set<String> out = new java.util.HashSet<>();
        try (PreparedStatement q = c.prepareStatement(postgres(c)
                ? "SELECT column_name FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = ?" : "SELECT name FROM pragma_table_info(?)")) {
            q.setString(1, table);
            try (ResultSet r = q.executeQuery()) {
                while (r.next()) out.add(r.getString(1).toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    private static String primary(Connection c, String table) throws SQLException {
        try (PreparedStatement q = c.prepareStatement(postgres(c)
                ? "SELECT a.attname FROM pg_index i JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = ANY (i.indkey) WHERE i.indisprimary AND i.indrelid = to_regclass(quote_ident(?))"
                : "SELECT name FROM pragma_table_info(?) WHERE pk > 0")) {
            q.setString(1, table);
            try (ResultSet r = q.executeQuery()) {
                String one = r.next() ? r.getString(1) : null;
                return one != null && !r.next() ? one : null;
            }
        }
    }

    private static BigDecimal number(ResultSet r, int column) throws SQLException {
        String s = r.getString(column);
        if (s == null || s.isBlank()) return BigDecimal.ZERO;
        try {
            return new BigDecimal(s.strip());
        } catch (NumberFormatException e) {
            throw new SQLException("not a number");
        }
    }

    private static String select(String value) {
        return String.join(", ", columns(value).stream().map(x -> "\"" + x.substring(1) + "\"").toList());
    }

    private static BigDecimal total(ResultSet r, String value, int from) throws SQLException {
        BigDecimal sum = BigDecimal.ZERO;
        for (String c : columns(value)) {
            BigDecimal n = number(r, from++);
            sum = c.startsWith("-") ? sum.subtract(n) : sum.add(n);
        }
        return sum.setScale(MONEY, RoundingMode.HALF_UP);
    }

    private static PreparedStatement where(Connection c, String sql, Rule r, String more) throws SQLException {
        StringBuilder s = new StringBuilder(sql);
        String glue = " WHERE ";
        for (Map.Entry<String, Object> e : r.where().entrySet()) {
            s.append(glue).append('"').append(e.getKey()).append(e.getValue() == null ? "\" IS NULL" : "\" = ?");
            glue = " AND ";
        }
        PreparedStatement q = c.prepareStatement(s + more);
        int i = 1;
        for (Object v : r.where().values()) if (v != null) set(q, i++, v);
        return q;
    }

    private static Reading look(Connection c, Rule r) throws SQLException {
        int broken = 0;
        List<String> values = new ArrayList<>();
        switch (r.kind()) {
            case NEVER_NEGATIVE -> {
                try (PreparedStatement q = where(c, "SELECT " + select(r.value()) + " FROM \"" + r.table() + "\"", r, ""); ResultSet s = q.executeQuery()) {
                    while (s.next()) {
                        BigDecimal n = total(s, r.value(), 1);
                        if (n.signum() < 0) broken++;
                        values.add(n.stripTrailingZeros().toPlainString());
                    }
                }
            }
            case USED_ONCE, UNIQUE -> {
                String key = String.join(", ", r.key().stream().map(k -> "\"" + k + "\"").toList());
                String set = String.join(" AND ", r.key().stream().map(k -> "\"" + k + "\" IS NOT NULL").toList());
                String filter = (r.where().isEmpty() ? " WHERE " : " AND ") + set;
                try (PreparedStatement q = where(c, "SELECT count(*) FROM \"" + r.table() + "\"", r, filter + " GROUP BY " + key); ResultSet s = q.executeQuery()) {
                    while (s.next()) { // how often each key is there; the keys themselves are never kept
                        if (s.getInt(1) > 1) broken++;
                        values.add(s.getString(1));
                    }
                }
            }
            case BASKET -> {
                Map<String, Map<String, BigDecimal>> lines = new java.util.HashMap<>();
                try (Statement q = c.createStatement(); ResultSet s = q.executeQuery("SELECT \"" + r.partsKey() + "\", \"" + r.key().get(0) + "\", \"" + r.partsValue() + "\" FROM \"" + r.partsTable() + "\"")) {
                    while (s.next()) lines.computeIfAbsent(String.valueOf(s.getString(1)), k -> new TreeMap<>()).merge(String.valueOf(s.getString(2)), number(s, 3), BigDecimal::add);
                }
                Map<String, Integer> owners = new java.util.HashMap<>();
                try (PreparedStatement q = where(c, "SELECT \"" + primary(c, r.table()) + "\"" + (r.value() == null ? "" : ", \"" + r.value() + "\"") + " FROM \"" + r.table() + "\"", r, ""); ResultSet s = q.executeQuery()) {
                    while (s.next()) {
                        List<String> in = new ArrayList<>();
                        lines.getOrDefault(s.getString(1), Map.of()).forEach((product, n) -> in.add(product + " x " + n.stripTrailingZeros().toPlainString()));
                        values.add(in.isEmpty() ? "empty" : String.join(", ", in));
                        if (r.value() != null && s.getString(2) != null && owners.merge(s.getString(2), 1, Integer::sum) == 2) broken++;
                    }
                }
            }
            case VALUE -> {
                String key = primary(c, r.table());
                String cols = String.join(", ", r.key().stream().map(k -> "\"" + k + "\"").toList());
                try (PreparedStatement q = where(c, "SELECT " + (key == null ? "" : "\"" + key + "\", ") + cols + " FROM \"" + r.table() + "\"", r, ""); ResultSet s = q.executeQuery()) {
                    while (s.next()) {
                        StringBuilder row = new StringBuilder();
                        for (int i = 1; i <= r.key().size(); i++) row.append(Columns.text(s, i + (key == null ? 0 : 1))).append(',');
                        // checksums only: the values themselves are never kept
                        values.add((key == null ? "" : PostgresReset.sha(Columns.text(s, 1))) + ROW + PostgresReset.sha(row.toString()));
                    }
                }
            }
            case SUM -> {
                Map<String, BigDecimal> parts = new java.util.HashMap<>();
                try (Statement q = c.createStatement(); ResultSet s = q.executeQuery("SELECT \"" + r.partsKey() + "\", " + select(r.partsValue()) + " FROM \"" + r.partsTable() + "\"")) {
                    while (s.next()) parts.merge(String.valueOf(s.getString(1)), total(s, r.partsValue(), 2), BigDecimal::add);
                }
                try (PreparedStatement q = where(c, "SELECT \"" + primary(c, r.table()) + "\", " + select(r.value()) + " FROM \"" + r.table() + "\"", r, ""); ResultSet s = q.executeQuery()) {
                    while (s.next()) {
                        BigDecimal total = total(s, r.value(), 2);
                        BigDecimal sum = parts.getOrDefault(s.getString(1), BigDecimal.ZERO);
                        if (total.compareTo(sum) != 0) broken++;
                        values.add(total.stripTrailingZeros().toPlainString() + "/" + sum.stripTrailingZeros().toPlainString());
                    }
                }
            }
        }
        values.sort(null);
        return new Reading(broken, values);
    }
}
