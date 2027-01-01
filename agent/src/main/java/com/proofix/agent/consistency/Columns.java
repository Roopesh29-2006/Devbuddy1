package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Rules.Watch;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Which columns the actions of a pair change, and which of those no rule watches: without this, a pair would be called clean
 * although a lost change was never looked for. Only checksums of the values are kept.
 */
final class Columns {
    private Columns() {}

    /**
     * One column of a table at one moment. {@code byRow}: its values, each with the key of its row; {@code values}: without;
     * {@code unwatched}: as byRow, but only the rows in which no rule compares this column; {@code number}: the column holds numbers.
     */
    record Print(Sum byRow, Sum values, Sum unwatched, boolean number) {
        static final Print NONE = new Print(new Sum(0, 0), new Sum(0, 0), new Sum(0, 0), false);
    }

    /** A checksum that doesn't depend on the order of what was added. */
    record Sum(long a, long b) {
        Sum plus(byte[] digest) {
            ByteBuffer d = ByteBuffer.wrap(digest);
            return new Sum(a + d.getLong(), b + d.getLong());
        }
    }

    /** The changed tables after the same was done twice. Another answer the second time says that something else was done. */
    record Twice(Map<String, Map<String, Print>> first, Map<String, Map<String, Print>> second, boolean sameAnswer) {}

    /** What a pair changes, as "table.column": nobody compares it, or it is another one each time the same is done. {@code important}: those of notWatched that look like an amount, a count, a state or an owner. */
    record Changed(Set<String> notWatched, Set<String> everyTime, Set<String> sideTables, Set<String> important) {
        static final Changed NOTHING = new Changed(Set.of(), Set.of(), Set.of(), Set.of());
    }

    private static final Pattern NUMBER = Pattern.compile("(?i)((unsigned |tiny|small|medium|big)?(int|integer|serial)\\b|int\\d|decimal|numeric|real|float|double|money|number).*");
    private static final Set<String> MATTERS = Set.of("status", "state", "stage", "paid", "owner", "user", "customer", "member", "holder",
            "amount", "total", "subtotal", "price", "cost", "fee", "tax", "discount", "balance", "credit", "debit", "quantity", "qty", "count", "sum", "stock");
    /** A number with such a name at its end is a name for a row, a place in a list or a size. */
    private static final Set<String> NO_AMOUNT = Set.of("id", "pk", "version", "position", "rank", "sort", "depth", "width", "height");

    /** A guess by the name and the type: only for which fields the person reads about first. All are in the full list. */
    static boolean important(String column, boolean number) {
        List<String> words = List.of(column.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT).split("[^a-z0-9]+"));
        return words.stream().anyMatch(MATTERS::contains) || number && !NO_AMOUNT.contains(words.get(words.size() - 1));
    }

    /** At most so many fields are named in the short line. */
    private static final int NAMED = 8;

    /** One line for the person; {@code ignored}: left out by the rules file. */
    static String line(Set<String> notWatched, Set<String> important, List<String> ignored) {
        int technical = notWatched.size() - important.size();
        List<String> names = important.stream().map(x -> x.substring(x.lastIndexOf('.') + 1)).toList();
        List<String> shown = new ArrayList<>(); // the table too, when two tables have a field of this name
        for (String x : important) {
            String name = x.substring(x.lastIndexOf('.') + 1);
            shown.add(names.stream().filter(name::equals).count() > 1 ? x : name);
        }
        String s = names.size() + " important " + (names.size() == 1 ? "field" : "fields") + " not watched"
                + (names.isEmpty() ? "" : ": " + String.join(", ", shown.subList(0, Math.min(NAMED, shown.size()))) + (shown.size() > NAMED ? " and " + (shown.size() - NAMED) + " more" : "")) + ".";
        if (technical > 0) s += " " + technical + " technical " + (technical == 1 ? "field" : "fields") + " left out.";
        if (!ignored.isEmpty()) s += " Left out on purpose by the rules file: " + String.join(", ", ignored) + ".";
        return s;
    }

    static String text(ResultSet r, int column) throws SQLException {
        if (Rules.postgres(r.getStatement().getConnection())) {
            String s = r.getString(column);
            return s == null ? "-" : s.length() + ":" + s;
        }
        byte[] b = r.getBytes(column); // SQLite: a text and a number in the same column stay different by their type
        return b == null ? "-" : r.getObject(column).getClass().getSimpleName() + HexFormat.of().formatHex(b);
    }

    /** {@code from}: the table as SQL; {@code name}: as a rules file would call it. The number a new row gets by itself is left out. */
    static Map<String, Print> of(Connection c, String from, String name, List<Watch> all) throws SQLException {
        List<Watch> watches = all.stream().filter(w -> w.table().equalsIgnoreCase(name)).toList();
        Set<String> keys = new TreeSet<>();
        String automatic = keys(c, from, name, keys);
        StringBuilder sql = new StringBuilder("SELECT t.*");
        for (Watch w : watches) if (w.rows() != null) sql.append(", CASE WHEN ").append(w.rows()).append(" THEN 1 ELSE 0 END");
        Map<String, Print> out = new TreeMap<>();
        try (PreparedStatement q = c.prepareStatement(sql + " FROM " + from + " t")) {
            int at = 1;
            for (Watch w : watches) if (w.rows() != null) for (Object v : w.values()) Rules.set(q, at++, v);
            if (!c.getAutoCommit()) q.setFetchSize(1000);
            try (ResultSet r = q.executeQuery()) {
                int conditions = (int) watches.stream().filter(w -> w.rows() != null).count();
                int columns = r.getMetaData().getColumnCount() - conditions;
                String[] names = new String[columns];
                Print[] now = new Print[columns];
                boolean[] number = new boolean[columns];
                for (int i = 0; i < columns; i++) {
                    names[i] = r.getMetaData().getColumnName(i + 1);
                    String type = r.getMetaData().getColumnTypeName(i + 1);
                    number[i] = type != null && NUMBER.matcher(type).matches();
                    now[i] = new Print(Print.NONE.byRow(), Print.NONE.values(), Print.NONE.unwatched(), number[i]);
                }
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                while (r.next()) {
                    StringBuilder key = new StringBuilder();
                    String[] values = new String[columns];
                    for (int i = 0; i < columns; i++) {
                        values[i] = text(r, i + 1);
                        if (keys.contains(names[i])) key.append(values[i]).append('|');
                    }
                    Set<String> watched = new TreeSet<>();
                    int n = columns;
                    for (Watch w : watches) if (w.rows() == null || r.getInt(++n) == 1) watched.addAll(w.columns());
                    for (int i = 0; i < columns; i++) {
                        byte[] byRow = sha.digest((key + values[i]).getBytes(StandardCharsets.UTF_8));
                        Print p = now[i];
                        now[i] = new Print(p.byRow().plus(byRow), p.values().plus(sha.digest(values[i].getBytes(StandardCharsets.UTF_8))),
                                watched.contains(names[i].toLowerCase(Locale.ROOT)) ? p.unwatched() : p.unwatched().plus(byRow), number[i]);
                    }
                }
                for (int i = 0; i < columns; i++) if (columns == 1 || !names[i].equals(automatic)) out.put(names[i], now[i]);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
        return out;
    }

    /** Fills in the columns of the key; returns the one the database fills by itself, or null. */
    private static String keys(Connection c, String from, String name, Set<String> keys) throws SQLException {
        String automatic = null;
        boolean postgres = Rules.postgres(c);
        try (PreparedStatement q = c.prepareStatement(postgres
                ? "SELECT a.attname, a.attidentity <> '' OR coalesce(pg_get_expr(d.adbin, d.adrelid) LIKE 'nextval(%', false) FROM pg_index i JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = ANY (i.indkey) "
                + "LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum WHERE i.indisprimary AND i.indrelid = to_regclass(?)"
                : "SELECT name, upper(type) = 'INTEGER' FROM pragma_table_info(?) WHERE pk > 0")) {
            q.setString(1, postgres ? from : name);
            try (ResultSet r = q.executeQuery()) {
                while (r.next()) {
                    keys.add(r.getString(1));
                    if (r.getBoolean(2)) automatic = r.getString(1);
                }
            }
        }
        return keys.size() == 1 ? automatic : null;
    }

    /**
     * {@code before}: the tables of the start; {@code after}: what was done, each entry twice from that start. A table that
     * one of them didn't change is as it was.
     */
    static Changed compare(Map<String, Map<String, Print>> before, List<Twice> after, List<String> ignored) {
        Set<String> changed = new TreeSet<>();
        Set<String> every = new TreeSet<>();
        Set<String> side = new TreeSet<>();
        Set<String> important = new TreeSet<>();
        before.forEach((table, columns) -> {
            boolean left = ConsistencyCheck.side(table);
            columns.forEach((column, was) -> {
                for (Twice twice : after) {
                    List<Print> now = Stream.of(twice.first(), twice.second()).map(m -> m.getOrDefault(table, columns).getOrDefault(column, Print.NONE)).toList();
                    if (now.stream().allMatch(p -> p.equals(was))) continue;
                    if (left) side.add(table);
                    else if (twice.sameAnswer() && now.stream().map(Print::values).distinct().count() > 1) every.add(table + "." + column);
                    else if (now.stream().anyMatch(p -> !p.unwatched().equals(was.unwatched()))) {
                        changed.add(table + "." + column);
                        if (important(column, was.number())) important.add(table + "." + column);
                    }
                }
            });
        });
        changed.removeAll(every);
        changed.removeIf(x -> ignored.stream().anyMatch(x.replace("\"", "")::equalsIgnoreCase));
        important.retainAll(changed);
        return new Changed(changed, every, side, important);
    }

    /** "a.x, a.y, b.z" as "a (x, y), b (z)". */
    static String grouped(Set<String> names) {
        Map<String, List<String>> by = new TreeMap<>();
        for (String n : names) by.computeIfAbsent(n.substring(0, n.lastIndexOf('.')), k -> new ArrayList<>()).add(n.substring(n.lastIndexOf('.') + 1));
        return names.isEmpty() ? "none" : String.join(", ", by.entrySet().stream().map(e -> e.getKey() + " (" + String.join(", ", e.getValue()) + ")").toList());
    }
}
