package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Actions.Check;
import com.proofix.agent.consistency.Actions.Pair;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One customer doing two things at once, in a small shop written in Java: the checker knows only its address and its database. */
class SameCustomerTest {

    private static final String RULES = """
            rules:
              - {name: stock, kind: never_negative, table: stock, value: have}
              - {name: total, kind: sum, table: sale, total: total, parts: {table: sale_line, key: sale_id, value: amount}}
              - {name: open basket, kind: basket, table: basket, where: {status: Open}, owner: owner_id, lines: {table: line, key: basket_id, product: product_id, count: quantity}}
              - {name: others, kind: value, table: note, columns: [what, n]}
              - {name: lines, kind: value, table: line, columns: [basket_id, product_id, quantity]}
              - {name: basket status, kind: value, table: basket, columns: [status]}
            """;
    private static final String SHOP = """
            personal: [basket, wishlist]
            shared: [stock, emails]
            actions:
              - {name: start, request: POST /start, only_prepares: true}
              - {name: fill, request: "POST /add?p=1", needs: [start], only_prepares: true}
            """;

    @TempDir
    Path dir;
    private Path db;
    private HttpServer server;
    private ExecutorService threads;
    private boolean fixed;
    private final CyclicBarrier meeting = new CyclicBarrier(2);
    private final AtomicInteger inside = new AtomicInteger();
    private final AtomicInteger mood = new AtomicInteger();
    private final AtomicInteger saves = new AtomicInteger();
    private String said;
    /** What a change did to the button "buy": "", "refuses", "half" or "oversells". */
    private String button = "";
    private Before kept;

    private int sql(String sql, Object... values) throws SQLException {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db + "?busy_timeout=5000"); PreparedStatement s = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
            if (!s.execute()) return s.getUpdateCount();
            try (ResultSet r = s.getResultSet()) {
                return r.next() ? r.getInt(1) : -1;
            }
        }
    }

    @BeforeEach
    void shop() throws Exception {
        db = dir.resolve("shop.db");
        for (String s : List.of("create table basket (id integer primary key, owner_id integer, status text)", "create table line (basket_id integer, product_id integer, quantity integer, unique (basket_id, product_id))",
                "create table stock (product_id integer primary key, have integer)", "insert into stock values (1, 50), (2, 50)", "create table sale (id integer primary key, total integer)",
                "create table sale_line (sale_id integer, amount integer)", "create table note (what text, n integer)", "create table stats (n integer)", "insert into stats values (0)",
                "create table access_log (what text)", "create table seen (id integer primary key)",
                "create table part (id integer primary key, quantity integer, batch text, changed_at text, changed_by text)", "insert into part values (1, 10, 'old', '-', '-'), (2, 10, 'old', '-', '-')")) sql(s);
        threads = Executors.newFixedThreadPool(8);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.setExecutor(threads);
        server.createContext("/", x -> {
            try (x) {
                inside.incrementAndGet();
                try {
                    answer(x);
                } catch (SQLException e) {
                    send(x, 500, "<title>Server error</title>");
                } finally {
                    inside.decrementAndGet();
                }
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        threads.shutdownNow();
    }

    private static void send(HttpExchange x, int status, String page) throws IOException {
        byte[] b = page.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "text/html");
        x.sendResponseHeaders(status, b.length);
        x.getResponseBody().write(b);
    }

    private static void go(HttpExchange x, String to) throws IOException {
        x.getResponseHeaders().set("Location", to);
        x.sendResponseHeaders(302, -1);
    }

    /** Both requests have looked before either writes, however busy the computer is; one alone goes on after a moment. */
    private void think() {
        try {
            meeting.await(250, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | BrokenBarrierException e) {
            meeting.reset();
        }
    }

    /** So the other one has written. */
    private static void pause() {
        try {
            Thread.sleep(60);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String text(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); java.sql.Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            return r.next() ? r.getString(1) : null;
        }
    }

    private void answer(HttpExchange x) throws IOException, SQLException {
        String cookie = String.valueOf(x.getRequestHeaders().getFirst("Cookie")).replaceAll("\\D", "");
        int me = cookie.isEmpty() ? 0 : Integer.parseInt(cookie);
        switch (x.getRequestURI().getPath()) {
            case "/start" -> {
                sql("insert into basket (status) values ('Open')");
                int id = sql("select max(id) from basket");
                sql("update basket set owner_id = ? where id = ?", id, id);
                x.getResponseHeaders().set("Set-Cookie", "customer=" + id + "; Path=/");
                go(x, "/");
            }
            case "/add" -> {
                int product = Integer.parseInt(x.getRequestURI().getQuery().replaceAll("\\D", ""));
                if (fixed) {
                    think();
                    sql("insert into line values (?, ?, 1) on conflict do update set quantity = quantity + 1", me, product);
                } else {
                    int has = sql("select quantity from line where basket_id = ? and product_id = ?", me, product);
                    think();
                    if (has < 0) sql("insert or replace into line values (?, ?, 1)", me, product);
                    else sql("update line set quantity = ? where basket_id = ? and product_id = ?", has + 1, me, product);
                }
                go(x, "/basket");
            }
            case "/buy" -> { // the planted double-click bug: looks first whether the basket is still open
                if (fixed ? sql("update basket set status = 'Bought' where id = ? and status = 'Open'", me) == 0 : sql("select count(*) from basket where id = ? and status = 'Open'", me) == 0) {
                    go(x, "/basket");
                    return;
                }
                if (button.equals("refuses")) { // a fake fix: nothing can go wrong, because nothing is bought
                    send(x, 200, "<title>Basket</title>");
                    return;
                }
                think();
                int n = sql("select sum(quantity) from line where basket_id = ?", me);
                int sale = sql("insert into sale (total) values (?) returning id", n);
                sql("insert into sale_line values (?, ?)", sale, n);
                if (!button.equals("half")) sql("update stock set have = have - ? where product_id = 1", button.equals("oversells") ? 100 : n);
                sql("update basket set status = 'Bought' where id = ?", me);
                go(x, "/thanks");
            }
            case "/checkout" -> { // the planted bug: reads the basket, and closes it with whatever came in since
                if (fixed) sql("update basket set status = 'Bought' where id = ?", me);
                int n = sql("select sum(quantity) from line where basket_id = ?", me);
                think();
                pause();
                sql("insert into sale_line values (1, ?)", n);
                if (!fixed) sql("update basket set status = 'Bought' where id = ?", me);
                go(x, "/thanks");
            }
            case "/put" -> { // into the open basket, or a new one
                think();
                if (sql("insert into line select id, 2, 1 from basket where owner_id = ? and status = 'Open'", me) == 0) {
                    sql("insert into line values (?, 2, 1)", sql("insert into basket (owner_id, status) values (?, 'Open') returning id", me));
                }
                go(x, "/basket");
            }
            case "/order" -> { // right, but the second of two at once finds no open basket and makes no new one
                int open = sql("select id from basket where owner_id = ? and status = 'Open'", me);
                if (open < 0) open = sql("insert into basket (owner_id, status) values (?, 'Open') returning id", me);
                think();
                sql("update basket set status = 'Bought' where id = ? and status = 'Open' and id in (select basket_id from line)", open);
                go(x, "/thanks");
            }
            case "/cart" -> { // an ordinary page, which gives everyone an open basket
                if (me > 0 && sql("select count(*) from basket where owner_id = ? and status = 'Open'", me) == 0) sql("insert into basket (owner_id, status) values (?, 'Open')", me);
                send(x, 200, "<title>Basket</title>");
            }
            case "/fragile" -> { // a page that can't show a sale without all its lines
                boolean half = sql("select count(*) from sale_line where amount <> (select sum(quantity) from line join basket on basket.id = basket_id where status = 'Bought')") > 0;
                send(x, half ? 500 : 200, "<title>Sales</title>");
            }
            case "/last" -> { // the planted bug: one is left, and both are told that they have it
                boolean mine = fixed ? sql("update stock set have = 0 where product_id = 2 and have = 1") > 0 : sql("select have from stock where product_id = 2") == 1;
                think();
                if (mine) sql("update stock set have = 0 where product_id = 2");
                go(x, mine ? "/thanks" : "/sold-out");
            }
            case "/join", "/wish" -> {
                sql("insert into note values (?, 1)", x.getRequestURI().getPath());
                sql("insert into access_log values ('x')");
                go(x, "/");
            }
            case "/news", "/rate" -> {
                sql(x.getRequestURI().getPath().equals("/news") ? "insert into seen default values" : "update stock set have = have where have < 0");
                sql("update stats set n = n + 1");
                go(x, "/");
            }
            case "/page" -> { // saves, then says it didn't, when two come at once
                think();
                boolean two = inside.get() > 1;
                sql("insert into note values ('page', 1)");
                think();
                send(x, 200, two ? "<title>Something went wrong</title>" : "<title>Saved 1</title>");
            }
            case "/mood" -> {
                think();
                sql("insert into note values ('mood', 1)");
                send(x, 200, "<title>Saved " + List.of("well", "fast", "again").get(mood.incrementAndGet() % 3) + "</title>");
            }
            case "/restock" -> { // the planted bug: writes back the text that it read
                String batch = text("select batch from part where id = 1");
                think();
                pause();
                if (fixed) sql("update part set quantity = quantity + 1, changed_at = ?, changed_by = 'r' where id = 1", System.nanoTime() + "");
                else sql("update part set quantity = quantity + 1, batch = ?, changed_at = ?, changed_by = 'r' where id = 1", batch, System.nanoTime() + "");
                go(x, "/");
            }
            case "/batch" -> {
                think();
                sql("update part set batch = 'new' where id = 1");
                go(x, "/");
            }
            case "/first" -> {
                boolean there = sql("select count(*) from seen where id = 7") > 0;
                think();
                if (!there) sql("insert into seen values (7)");
                sql("insert into note values ('first', 1)");
                go(x, "/");
            }
            case "/preorder" -> { // sells what isn't there, on purpose
                sql("update stock set have = have - 100 where product_id = 1");
                go(x, "/thanks");
            }
            case "/count" -> { // keeps its number in a file, not in the database
                Path file = dir.resolve("copy").resolve("count.txt");
                int n = Files.exists(file) ? Integer.parseInt(Files.readString(file)) : 0;
                Files.writeString(file, String.valueOf(n + 1));
                sql("insert into note values ('count', ?)", n);
                go(x, "/");
            }
            case "/refuses" -> send(x, 200, "<title>Please enter a valid address</title>");
            case "/form" -> send(x, 200, "<title>Form</title><script>var app = {'pageSecret': \"s3cret\"}</script>");
            case "/guarded" -> {
                if (!"s3cret".equals(x.getRequestHeaders().getFirst("X-Secret"))) {
                    send(x, 403, "<title>No</title>");
                    return;
                }
                sql("insert into note values ('guarded', 1)");
                go(x, "/");
            }
            case "/fails" -> send(x, 500, "<title>Server error</title>");
            default -> send(x, 200, "<title>Shop</title>");
        }
    }

    private int check(String actions) throws Exception {
        return check(actions, RULES);
    }

    private PairRunner.Place place() {
        return new SqlitePlace("http://127.0.0.1:" + server.getAddress().getPort(), () -> List.of(db),
                () -> DatabaseReset.take(dir, List.of(db), dir.resolve("saved-" + saves.incrementAndGet())), () -> 0, () -> null);
    }

    private int tries(String actions, boolean yes, List<String> asked) throws Exception {
        sql("update stock set have = 50 where product_id = 1"); // the last check left its last run; a real copy is new each time
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            return ConsistencyTry.run(place(), Actions.parse(actions), Rules.parse(RULES), Map.of(), q -> asked.add(q.question()) && yes, Remembered.of(dir.resolve("home"), dir), new PrintStream(bytes, true, StandardCharsets.UTF_8));
        } finally {
            said = bytes.toString(StandardCharsets.UTF_8);
        }
    }

    private int check(String actions, String rules) throws Exception {
        return check(actions, rules, 6, place());
    }

    private int check(String actions, String rules, int runs, PairRunner.Place place) throws Exception {
        sql("update stock set have = 50 where product_id = 1"); // the last check left its last run; a real copy is new each time
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            return ConsistencyCheck.run(place, Actions.parse(actions), Rules.parse(rules), runs, Map.of(), Map.of(), q -> true, Remembered.of(dir.resolve("home"), dir), new PrintStream(bytes, true, StandardCharsets.UTF_8));
        } finally {
            said = bytes.toString(StandardCharsets.UTF_8);
        }
    }

    private static final String PAIRS = """
            pairs:
              - {first: buy, second: buy, customers: 1}
              - {first: join, second: join, customers: 2}
            """ + SHOP + """
              - {name: buy, request: POST /buy, needs: [start, fill], touches: [basket, stock], buys: true}
              - {name: join, request: POST /join, touches: [emails]}
            """;

    /** A first check, kept for after the fix. */
    private void before() throws Exception {
        sql("update stock set have = 50 where product_id = 1");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ConsistencyCheck.run(place(), Actions.parse(PAIRS), Rules.parse(RULES), 12, Map.of(), Map.of(), q -> true, Remembered.of(dir.resolve("home"), dir),
                (tests, alone) -> kept = new Before("2030-01-01T10:00:00+01:00", "a".repeat(40), "", 12, 5, PAIRS, RULES, null, tests, alone), new PrintStream(bytes, true, StandardCharsets.UTF_8));
    }

    /** The same after a change; gives what would be kept as the next "before", or null. */
    private Before again() throws Exception {
        sql("update stock set have = 50 where product_id = 1");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Before[] next = {null};
        AgainCheck.run(place(), kept, "b".repeat(40), "2030-01-02T10:00:00+01:00", 5, q -> true, Remembered.of(dir.resolve("home"), dir), true, b -> next[0] = b, new PrintStream(bytes, true, StandardCharsets.UTF_8));
        said = bytes.toString(StandardCharsets.UTF_8);
        String told = said.contains(AgainCheck.DETAILS) ? said.substring(0, said.indexOf(AgainCheck.DETAILS)) : said;
        assertFalse(told.toLowerCase().matches("(?s).*\\b(fixed|proven|safe)\\b.*"), told);
        return next[0];
    }

    /** What is said about one test, with its notes. */
    private String compared(String test) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\S.*: " + java.util.regex.Pattern.quote(test) + "\\n(?: {4}.*\\n)+").matcher(said);
        assertTrue(m.find(), test + " is not in\n" + said);
        return m.group();
    }

    @Test
    void afterARealFixItIsNotFoundAgainAndAllTestsAreDone() throws Exception {
        before();
        fixed = true;
        Before next = again();
        assertTrue(compared("buy + buy (same customer)").startsWith("Not found again in 12 tries: "), said);
        assertTrue(compared("buy + buy (same customer)").contains("    Before: Problem: wrong data in 10 of 10 tries.\n    Now: No problem found in "), said);
        assertTrue(compared("join + join (two customers)").startsWith("No problem before, and none found now in 12 tries: "), said);
        assertEquals(2, next.tests().size(), "the next check after another fix compares with this one");
    }

    @Test
    void withoutAFixItIsStillThere() throws Exception {
        before();
        again();
        assertTrue(compared("buy + buy (same customer)").startsWith("Still there: "), said);
    }

    @Test
    void aFakeFixThatOnlyBreaksTheButtonIsNeverAGoodResult() throws Exception {
        before();
        for (String how : List.of("refuses", "half")) {
            button = how;
            assertEquals(null, again(), "it is nothing to compare with later");
            String buy = compared("buy + buy (same customer)");
            assertTrue(buy.startsWith("This action stopped working: "), said);
            assertTrue(buy.contains(how.equals("half") ? "it no longer saves anything in the table stock" : "the app answers, but saves nothing") && buy.contains("Not tried at the same moment"), said);
            assertFalse(buy.contains("Not found"), said);
            assertTrue(compared("join + join (two customers)").startsWith("No problem before"), "the others are still tried\n" + said);
        }
    }

    @Test
    void whatGotWorseComesFirst() throws Exception {
        fixed = true;
        before();
        fixed = false;
        again();
        assertTrue(compared("buy + buy (same customer)").startsWith("This got worse after your change: "), said);
        assertTrue(said.indexOf("This got worse") < said.indexOf("No problem before"), said);
        fixed = true; // and a change that is wrong even without any overlap: no try would differ from the two orders
        button = "oversells";
        again();
        assertTrue(compared("buy + buy (same customer)").startsWith("This got worse after your change: ") && said.contains("even when one person does it alone: \"stock\""), said);
    }

    @Test
    void aRuleThatNoLongerFitsIsNotCompared() throws Exception {
        before();
        sql("alter table note rename column n to amount");
        assertEquals(null, again());
        assertTrue(compared("join + join (two customers)").startsWith("Can't compare: ") && compared("join + join (two customers)").contains("the table note has no column n"), said);
        assertTrue(compared("buy + buy (same customer)").startsWith("Still there: "), "the others are still tried\n" + said);
    }

    private String about(String check) {
        int at = said.indexOf("\n" + check + ": ");
        assertTrue(at >= 0, check + " is not in\n" + said);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\n(?! )").matcher(said);
        return said.substring(at, m.find(at + 1) ? m.start() : said.length());
    }

    private static final String BUYING = SHOP + """
              - {name: buy, request: POST /buy, needs: [start, fill], touches: [basket, stock], buys: true}
              - {name: add, request: "POST /add?p=1", needs: [start], touches: [basket]}
              - {name: add another, request: "POST /add?p=2", needs: [start], touches: [basket]}
            """;

    @Test
    void aDoubleClickIsCaught() throws Exception {
        assertEquals(ConsistencyCheck.NOT_CLEAN, check(BUYING));
        String buy = about("buy + buy (same customer)");
        assertTrue(buy.contains(": INCONSISTENT. 6 of 6 runs overlapped.") && buy.contains("values of \"stock\" that neither order gives") && buy.contains("values of \"total\""), said);
        assertTrue(about("buy + buy (two customers)").contains(": clean."), said);
        String add = about("add + add (same customer)");
        assertTrue(add.contains("INCONSISTENT") && add.contains("values of \"open basket\" that neither order gives"), said);
        assertTrue(about("add + add another (same customer)").contains(": clean."), said);
        assertFalse(said.contains("add + add (two customers)"), "a basket is personal\n" + said);
        assertTrue(said.contains("stock (2 watched)") && said.contains("open basket (2 watched)"), said);
    }

    @Test
    void theSameShopWithoutTheBugIsClean() throws Exception {
        fixed = true;
        int code = check(BUYING.replaceAll("(?m)^ *- \\{name: add another.*\\n", ""));
        assertTrue(about("buy + buy (same customer)").contains(": clean. 6 of 6 runs overlapped."), said);
        assertTrue(about("add + add (same customer)").contains(": clean. 6 of 6 runs overlapped."), said);
        assertFalse(said.contains("INCONSISTENT") || said.contains("ERROR"), said);
        assertEquals(said.contains("NOT PROVEN SAFE") ? ConsistencyCheck.NOT_CLEAN : ConsistencyCheck.CLEAN, code, said);
    }

    @Test
    void pairsThatShareNothingAreListedButHiddenSharingIsChecked() throws Exception {
        check(SHOP + """
                  - {name: join, request: POST /join, touches: [emails]}
                  - {name: buy, request: POST /buy, needs: [start, fill], touches: [basket, stock], buys: true}
                  - {name: news, request: POST /news, touches: [emails]}
                  - {name: rate, request: POST /rate, touches: [wishlist]}
                """);
        assertTrue(said.contains("\nNot checked:\n") && said.contains("    join + buy: share nothing (emails; basket, stock)\n"), said);
        for (String who : List.of("same customer", "two customers")) {
            assertTrue(about("news + rate (" + who + ")").contains("run because both change the table stats, although the actions file says they share nothing"), said);
        }
        assertFalse(said.contains("join + buy ("), said);
    }

    @Test
    void sessionAndLogTablesAreLeftOut() throws Exception {
        sql("create table note_wish (n integer)");
        check(SHOP + """
                  - {name: join, request: POST /join, touches: [emails]}
                  - {name: first, request: POST /first, touches: [wishlist]}
                """);
        assertTrue(about("join + first (same customer)").contains("both change the table note,"), said);
        for (String side : List.of("django_session", "access_log", "sessions", "django_admin_log", "LogEntry", "userSession")) assertTrue(ConsistencyCheck.side(side), side);
        for (String real : List.of("blog", "catalogue", "login_token", "dialog", "obsession", "stats")) assertFalse(ConsistencyCheck.side(real), real);
    }

    @Test
    void anAnswerThatNoOrderGivesHasItsOwnLine() throws Exception {
        assertEquals(ConsistencyCheck.NOT_CLEAN, check(SHOP + """
                  - {name: page, request: POST /page, touches: [wishlist]}
                """));
        String page = about("page + page (same customer)");
        assertTrue(page.contains(": LOOK AT THIS: a page that neither order gives in 6 of 6 runs.") && page.contains("6: consistent"), said);
        assertTrue(page.contains("an answer that neither order gives in 6 of 6 runs (status 200, another page: ") && page.contains("; in 6 of them the data was saved correctly all the same"), said);
    }

    @Test
    void answersThatChangeByThemselvesAreNotCounted() throws Exception {
        check(SHOP + """
                  - {name: mood, request: POST /mood, touches: [wishlist]}
                """);
        String mood = about("mood + mood (same customer)");
        assertTrue(mood.contains("answers not compared: the same order gave different answers without any overlap") && !mood.contains("an answer that neither"), said);
    }

    @Test
    void aServerErrorIsTheHeadline() throws Exception {
        assertEquals(ConsistencyCheck.NOT_CLEAN, check(SHOP + """
                  - {name: first, request: POST /first, touches: [stock]}
                  - {name: page, request: POST /page, touches: [emails]}
                """));
        String first = about("first + first (two customers)");
        assertTrue(first.contains(": SERVER ERROR in ") && first.contains(" of 6 runs. 6 of 6 runs overlapped.") && first.contains("(status 500: "), said);
        assertTrue(said.indexOf("SERVER ERROR") < said.indexOf("Rules checked"), said);
    }

    private static final String LOST = SHOP + """
              - {name: buy, request: POST /checkout, needs: [start, fill], touches: [basket]}
              - {name: add another, request: POST /put, needs: [start], touches: [basket]}
            """;
    /** No rule compares a basket with its sale. */
    private static final String EACH_TABLE = """
            rules:
              - {name: open baskets, kind: basket, table: basket, where: {status: Open}, lines: {table: line, key: basket_id, product: product_id, count: quantity}}
              - {name: closed baskets, kind: basket, table: basket, where: {status: Bought}, lines: {table: line, key: basket_id, product: product_id, count: quantity}}
              - {name: sold, kind: value, table: sale_line, columns: [amount]}
            """;

    /** The item is in the closed basket, as if it came first, but was not sold, as if it came last. Every table alone looks right. */
    @Test
    void anItemLostWhileBuyingIsCaughtWithoutARuleThatComparesTheTables() throws Exception {
        assertEquals(ConsistencyCheck.NOT_CLEAN, check(LOST, EACH_TABLE));
        String pair = about("buy + add another (same customer)");
        assertTrue(pair.contains(": INCONSISTENT. 6 of 6 runs overlapped."), said);
        assertTrue(pair.contains("each possible, but no single order gives them together: \"closed baskets\", \"open baskets\", \"sold\" in 6 of 6 runs"), said);
        assertFalse(pair.contains("values of") || pair.contains("broke"), said);
    }

    @Test
    void theFixedCheckoutLosesNothing() throws Exception {
        fixed = true;
        check(LOST, EACH_TABLE);
        String pair = about("buy + add another (same customer)");
        assertTrue(pair.contains("6: consistent") && !pair.contains("INCONSISTENT") && !pair.contains("ANSWER"), said);
    }

    private static final String ORDER = SHOP + "  - {name: order, request: POST /order, needs: [start, fill], touches: [basket]}\n";
    private static final String BASKETS = EACH_TABLE.replaceAll("(?m)^.*name: sold.*\\n", "");

    @Test
    void whatTheNextPageRepairsIsNoFaultButIsNeverHidden() throws Exception {
        assertEquals(ConsistencyCheck.NOT_CLEAN, check(ORDER, BASKETS));
        assertTrue(about("order + order (same customer)").contains(": INCONSISTENT. 6 of 6 runs overlapped."), said);
        assertFalse(said.contains("ext page"), said);

        check("next_page: /cart\n" + ORDER, BASKETS);
        String pair = about("order + order (same customer)");
        assertTrue(pair.contains(". REPAIRED ITSELF ON THE NEXT PAGE in 6 of 6 runs. 6 of 6 runs overlapped.") && pair.contains("6: consistent"), said);
        assertTrue(pair.contains("repaired itself on the next page in 6 of 6 runs: right after the two actions the data was one that no order gives (\"open baskets\")"), said);
        assertFalse(pair.contains("INCONSISTENT") || pair.contains("ANSWER"), said);
        assertTrue(said.contains("\nNext page, opened after every try before the verdict: /cart (opening it alone changes no table).\n"), said);
    }

    @Test
    void whatTheNextPageDoesNotRepairStaysWrong() throws Exception {
        assertEquals(ConsistencyCheck.NOT_CLEAN, check("next_page: /cart\n" + LOST, EACH_TABLE));
        String pair = about("buy + add another (same customer)");
        assertTrue(pair.contains(": INCONSISTENT. 6 of 6 runs overlapped.") && !pair.contains("epaired"), said);
    }

    @Test
    void anErrorOfTheNextPageIsAnError() throws Exception {
        assertEquals(ConsistencyCheck.NOT_CLEAN, check("next_page: /fragile\n" + LOST, EACH_TABLE));
        String pair = about("buy + add another (same customer)");
        assertTrue(pair.contains(": INCONSISTENT. SERVER ERROR in 6 of 6 runs.") && pair.contains("the next page: status 500: 6"), said);
    }

    @Test
    void theNextPageMustBeAnOrdinaryOne() {
        for (String bad : List.of("/logout", "/accounts/sign-out/", "/basket/1/delete", "/x?do=remove", "http://example.com/", "//example.com/")) {
            assertThrows(Rules.Unusable.class, () -> Actions.parse("next_page: " + bad + "\n" + ORDER), bad);
        }
    }

    private static final String LAST = "shared: [stock]\nactions:\n  - {name: take the last one, request: POST /last, touches: [stock]}\n";
    private static final String STOCK = "rules:\n  - {name: stock, kind: never_negative, table: stock, value: have}\n";

    /** Each answer is given by one of the orders and the data is right, but no order says yes to both. */
    @Test
    void twoAnswersThatDoNotGoTogetherAreCaught() throws Exception {
        sql("update stock set have = 1 where product_id = 2");
        assertEquals(ConsistencyCheck.NOT_CLEAN, check(LAST, STOCK), said);
        String pair = about("take the last one + take the last one (two customers)");
        assertTrue(pair.contains(": ANSWER THAT NEITHER ORDER GIVES in 6 of 6 runs.") && pair.contains("(each answer is possible, but not both with this data: 6)"), said);
        fixed = true;
        sql("update stock set have = 1 where product_id = 2"); // the first check took it
        assertEquals(ConsistencyCheck.CLEAN, check(LAST, STOCK), said);
    }

    /** One customer who clicked twice and sees the thank-you page twice has one order, and nothing to complain about. */
    @Test
    void theSameForOneCustomerIsNoProblemButIsNamed() throws Exception {
        sql("update stock set have = 1 where product_id = 2");
        assertEquals(ConsistencyCheck.CLEAN, check(LAST.replace("shared", "personal"), STOCK), said);
        String pair = about("take the last one + take the last one (same customer)");
        assertTrue(pair.contains(": clean. 6 of 6 runs overlapped."), said);
        assertTrue(pair.contains("not a problem: in 6 of 6 runs the two answers fit no single order, but it is the same customer, the data is right, and each answer is normal by itself"), said);
    }

    /** An unknown page may hide something, but it is no proven bug: all runs are done. */
    @Test
    void anUnknownPageEndsNoTestEarly() throws Exception {
        check(SHOP + "  - {name: page, request: POST /page, touches: [wishlist]}\n", RULES, 12, place());
        String page = about("page + page (same customer)");
        assertTrue(page.contains("LOOK AT THIS") && !page.contains("stopped after") && page.contains(" of 12 runs overlapped"), said);
    }

    private static final String PARTS = """
            shared: [part]
            actions:
              - {name: restock, request: POST /restock, touches: [part]}
              - {name: change batch, request: POST /batch, touches: [part]}
            """;
    private static final String QUANTITY = "rules:\n  - {name: quantity, kind: never_negative, table: part, value: quantity}\n";
    private static final String BATCH = "  - {name: batch text, kind: value, table: part, columns: [batch]}\n";

    @Test
    void aChangedColumnThatNoRuleWatchesIsNeverJustClean() throws Exception {
        assertEquals(ConsistencyCheck.NOT_CLEAN, check(PARTS, QUANTITY));
        String pair = about("restock + change batch (two customers)");
        assertTrue(pair.contains(": NOTHING WRONG IN WHAT WAS WATCHED, 2 columns not watched. 6 of 6 runs overlapped."), said);
        assertTrue(pair.contains("Not watched, a lost change here would not be seen: part (batch, changed_by)"), said);
        assertTrue(about("change batch + change batch (two customers)").contains("NOT COVERED: no rule sees anything change") && about("change batch + change batch (two customers)").contains("part (batch)"), said);
        assertTrue(said.contains("\nChanges every time, so not compared: part (changed_at).\n") && said.contains("\nIgnored by the rules file: none.\n"), said);
        assertFalse(said.contains(": clean"), said);
        assertTrue(said.contains("\nFields: 0 important fields not watched. 2 technical fields left out.\n"), said);
    }

    @Test
    void aValueRuleFindsTheLostText() throws Exception {
        assertEquals(ConsistencyCheck.NOT_CLEAN, check(PARTS, QUANTITY + BATCH + "ignore: [part.changed_by]\n"));
        String pair = about("restock + change batch (two customers)");
        assertTrue(pair.contains(": INCONSISTENT. 6 of 6 runs overlapped.") && pair.contains("values of \"batch text\" that neither order gives (a lost or an extra change) in 6 of 6 runs"), said);
        assertTrue(said.contains("\nChanges every time, so not compared: part (changed_at).\n") && said.contains("\nIgnored by the rules file: part (changed_by).\n"), said);
        assertFalse(said.contains("Not watched") || said.contains("old") || said.contains("new"), "never a value\n" + said);
    }

    @Test
    void theFixedAppIsCleanWithTheValueRule() throws Exception {
        fixed = true;
        assertEquals(ConsistencyCheck.CLEAN, check(PARTS, QUANTITY + BATCH + "ignore: [part.changed_by]\n"), said);
        assertTrue(about("restock + change batch (two customers)").contains(": clean. 6 of 6 runs overlapped."), said);
    }

    @Test
    void aRuleForOneRowDoesNotWatchTheOthers() throws Exception {
        check(PARTS, QUANTITY + BATCH.replace("columns", "where: {id: 2}, columns") + "ignore: [part.changed_by]\n");
        assertTrue(about("restock + change batch (two customers)").contains("1 column not watched") && about("restock + change batch (two customers)").contains("part (batch)"), said);
        check(PARTS, QUANTITY + BATCH.replace("columns", "where: {id: 1}, columns") + "ignore: [part.changed_by]\n");
        assertFalse(said.contains("Not watched"), said);
        assertThrows(Rules.Unusable.class, () -> check(PARTS, QUANTITY + "ignore: [part.nothing]\n"));
        assertThrows(Rules.Unusable.class, () -> check(PARTS, QUANTITY + "ignore: part\n"));
    }

    @Test
    void whoDoesAPairFollowsFromWhatItTouches() throws Exception {
        Actions a = Actions.parse("""
                personal: [basket]
                shared: [stock, emails]
                actions:
                  - {name: add, request: POST /a, touches: [basket]}
                  - {name: both, request: POST /b, touches: [basket, stock]}
                  - {name: ship, request: POST /c, touches: [stock]}
                  - {name: join, request: POST /d, touches: [emails]}
                  - {name: buy, request: POST /e, touches: [stock], buys: true}
                  - {name: unknown, request: POST /f}
                """);
        Map<String, String> expect = Map.of("add + add", "[true]", "both + both", "[true, false]", "add + both", "[true]", "ship + ship", "[false]", "ship + buy", "[true, false]", "buy + buy", "[true, false]",
                "join + buy", "[]", "add + unknown", "[true, false]", "add + ship", "[]");
        for (Pair p : a.pairs()) if (expect.containsKey(p.name())) assertEquals(expect.get(p.name()), a.checks(p).stream().map(Check::same).toList().toString(), p.name());
        for (String bad : List.of("actions:\n  - {name: a, request: POST /a, touches: [basket]}", "personal: [x]\nshared: [x]\nactions:\n  - {name: a, request: POST /a}")) {
            assertThrows(Rules.Unusable.class, () -> Actions.parse(bad), bad);
        }
    }

    @Test
    void theCheckerKnowsNothingOfPythonOrOfHowTheAppWasStarted() throws Exception {
        Path main = Path.of("src/main/java/com/proofix/agent/consistency");
        for (String f : List.of("Actions", "Checker", "Columns", "ConsistencyCheck", "ConsistencyTry", "DatabaseReset", "FileReset", "Locked", "PairRunner", "Person", "PlaceWithFiles", "PostgresReads", "Remembered", "Tried", "PostgresPlace", "PostgresReset", "PrivatePostgres", "Report", "Rules", "SqlitePlace")) {
            String code = Files.readString(main.resolve(f + ".java"));
            assertFalse(code.matches("(?is).*(python|flask|django|isolatedcopy|agent\\.polyglot).*"), f);
        }
    }

    @Test
    void everyActionIsTriedAloneAndCorrectedThreeTimesAtMost() throws Exception {
        String shop = SHOP + "  - {name: buy, request: POST /buy, needs: [start, fill]}\n  - {name: pay, request: POST /fails, form: {n: \"%s\"}}\n";
        for (int left = 3; left > 0; left--) {
            assertEquals(ConsistencyCheck.NOT_CLEAN, tries(shop.formatted(left), true, new java.util.ArrayList<>()));
            assertTrue(said.contains("    buy: answered with status 302, changes basket, sale, sale_line, stock; reads not known\n"), said);
            assertTrue(said.contains("    pay: failed: status 500; " + left + " correction"), said);
        }
        tries(shop.formatted(0), true, new java.util.ArrayList<>());
        assertTrue(said.contains("    pay: COULDN'T RUN: status 500; no corrections are left"), said);
        tries(shop.formatted(9).replace("/fails", "/page"), true, new java.util.ArrayList<>()); // it would work now, but the tries are used up
        assertTrue(said.contains("    pay: COULDN'T RUN: it failed 4 times"), said);
    }

    /** A form that refuses its fields answers with status 200 too. */
    @Test
    void anActionThatChangesNothingDidNotWork() throws Exception {
        String shop = "actions:\n  - {name: join, only_prepares: true, request: POST /refuses, form: {mail: a}}\n  - {name: save, request: POST /refuses}\n  - {name: pay, request: POST /fails, needs: [join]}\n"
                + "  - {name: wish, request: POST /wish}\n  - {name: look, request: GET /page-that-only-shows}\n";
        assertEquals(ConsistencyCheck.NOT_CLEAN, tries(shop, true, new java.util.ArrayList<>()));
        assertTrue(said.contains("    save: failed: this changed nothing, check the form; 3 corrections are left\n"), said);
        assertTrue(said.contains("\"join\" comes first for others, and alone this changed nothing, check the form\n"), said);
        assertTrue(said.contains("    look: answered with status 200, changes no table"), said);
        assertFalse(said.contains("save + save"), said);
    }

    @Test
    void aSecretOfThePageIsSentInAHeaderAndNeverShown() throws Exception {
        String shop = "actions:\n  - {name: save, request: POST /guarded, json: {a: 1}%s}\n";
        tries(shop.formatted(""), true, new java.util.ArrayList<>());
        assertTrue(said.contains("    save: failed: status 403"), said);
        tries(shop.formatted(", from: /form, token: {header: X-Secret, named: pageSecret}"), true, new java.util.ArrayList<>());
        assertTrue(said.contains("    save: answered with status 302, changes note"), said);
        assertFalse(said.contains("s3cret"), said);
        tries(shop.formatted(", from: /form, token: {header: X-Secret, named: other}"), true, new java.util.ArrayList<>());
        assertTrue(said.contains("the page has no value named other, which the request needs"), said);
        for (String bad : List.of("{header: Cookie, named: a}", "{header: Host, named: a}", "{header: X-A}", "{header: \"X A\", named: a}")) {
            org.junit.jupiter.api.Assertions.assertThrows(Rules.Unusable.class, () -> Actions.parse(shop.formatted(", token: " + bad)), bad);
        }
    }

    /** Whoever started the app hears the secret, so that the app's own output doesn't keep it. */
    @Test
    void aSecretOfThePageIsNamedToWhoeverKeepsTheLog() throws Exception {
        java.nio.file.Path root = java.nio.file.Files.createDirectory(dir.resolve("copy"));
        List<String> hidden = new java.util.concurrent.CopyOnWriteArrayList<>();
        PairRunner.Place place = new PlaceWithFiles(place(), root, dir.resolve("beside"), () -> List.of(db), hidden::add);
        String shop = "actions:\n  - {name: save, request: POST /guarded, json: {a: 1}, from: /form, token: {header: X-Secret, named: pageSecret}}\n";
        ConsistencyTry.run(place, Actions.parse(shop), Rules.parse(RULES), Map.of(), q -> true, Remembered.of(dir.resolve("home"), dir), new PrintStream(new ByteArrayOutputStream()));
        assertEquals(java.util.Set.of("s3cret"), java.util.Set.copyOf(hidden));
    }

    /** Doing it again after the first one has ended saves it again: only the person knows whether that is right. */
    @Test
    void savedTwoTimesIsAQuestionAndNoBug() throws Exception {
        String shop = "pairs: [{first: wish, second: wish, customers: 1}]\nactions:\n  - {name: wish, request: POST /wish}\n";
        String rules = "rules:\n  - {name: notes, kind: value, table: note, columns: [what, n]}\n";
        assertEquals(ConsistencyCheck.CLEAN, check(shop, rules), said);
        assertTrue(said.contains("Pressed two times: \"wish\" is saved two times (note), also without any overlap. A question for the person, not a bug\n"), said);
        Actions a = Actions.parse(shop);
        ConsistencyCommand.twice(dir.resolve("home"), dir, a, "wish", new PrintStream(new ByteArrayOutputStream()));
        check(shop, rules);
        assertTrue(said.contains("\"wish\" is saved two times. You said that this is right\n"), said);
        assertTrue(said.contains("wish + wish (same customer): clean"), "it is still tested\n" + said);
        check(shop.replace("customers: 1", "customers: 2"), rules);
        assertFalse(said.contains("Pressed two times"), "two people may both do it\n" + said);
        check(shop.replace("wish", "first"), rules.replace("notes, kind: value, table: note, columns: [what, n]", "seen, kind: value, table: seen, columns: [id]"));
        assertFalse(said.contains("(note, seen)"), said);
    }

    /** Before the person is asked: what the actions changed and no rule watches, the amounts first. */
    @Test
    void theTryNamesWhatNoRuleWatches() throws Exception {
        String rules = "rules:\n  - {name: batch, kind: value, table: part, columns: [batch]}\n";
        assertEquals(ConsistencyCheck.CLEAN, tries(PARTS, rules), said);
        assertTrue(said.contains("\n    looks important: part (quantity)\n    looks technical: part (changed_by)\n    another value every time, so it can't be compared: part (changed_at)\n"
                + "Fields: 1 important field not watched: quantity. 1 technical field left out.\n"), said);
        tries(PARTS, rules + "ignore: [part.quantity]\n");
        assertTrue(said.contains("Fields: 0 important fields not watched. 1 technical field left out. Left out on purpose by the rules file: part.quantity.\n"), said);
        assertTrue(java.util.regex.Pattern.compile("(?m)^Takes at most about [1-9]\\d* s: restock \\+ restock \\(two customers\\)$").matcher(said).find(), said);
        tries(PARTS, QUANTITY);
        assertTrue(said.contains("    looks important: none\n"), said);
    }

    private int tries(String actions, String rules) throws Exception {
        sql("update part set quantity = 10, batch = 'old', changed_at = '-', changed_by = '-' where id = 1"); // as above: a real copy is new each time
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            return ConsistencyTry.run(place(), Actions.parse(actions), Rules.parse(rules), Map.of(), q -> true, Remembered.of(dir.resolve("home"), dir), new PrintStream(bytes, true, StandardCharsets.UTF_8));
        } finally {
            said = bytes.toString(StandardCharsets.UTF_8);
        }
    }

    @Test
    void whatIsNormalIsAskedOnceAndNeverHiddenSilently() throws Exception {
        String shop = "shared: [stock]\nactions:\n  - {name: preorder, request: POST /preorder, touches: [stock]}\n";
        List<String> asked = new java.util.ArrayList<>();
        tries(shop, false, asked);
        assertEquals(1, asked.size());
        assertTrue(said.contains("The rule \"stock\" is broken after \"preorder\" alone, without any overlap: an ordinary bug"), said);
        check(shop);
        assertTrue(said.contains("\"stock\" is also broken without any overlap: an ordinary bug"), said);
        tries(shop, true, asked);
        assertEquals(2, asked.size(), "a no is not remembered");
        assertTrue(said.contains("HIDDEN from the problems, because you said this is normal"), said);
        tries(shop, true, asked);
        assertEquals(2, asked.size());
        assertTrue(said.contains("HIDDEN from the problems, because you said this is normal"), said);
        check(shop);
        assertTrue(said.contains("\"stock\" is also broken without any overlap: HIDDEN from the problems, because you said this is normal"), said);
    }

    @Test
    void aTestThatIsNormalIsNotRunButNamed() throws Exception {
        check("pairs: [{first: wish, second: wish, customers: 1}]\nnormal: [{first: last, second: last, customers: 2}]\nactions:\n  - {name: last, request: POST /last}\n  - {name: wish, request: POST /wish}\n");
        assertTrue(said.contains("last + last (two customers): HIDDEN, because you said this is normal"), said);
        assertTrue(Remembered.of(dir.resolve("home"), dir).normal().stream().anyMatch(x -> x.what().equals("last + last (two customers)")));
        String shop = "shared: [stock]\nactions:\n  - {name: last, request: POST /last, touches: [stock]}\n";
        Actions a = Actions.parse(shop);
        Remembered.of(dir.resolve("home"), dir).normal(Remembered.test(a, a.checks(a.pairs().get(0)).get(0)));
        check(shop);
        assertTrue(said.contains("last + last (two customers): HIDDEN, because you said this is normal"), said);
    }

    @Test
    void theSameProblemEndsATestEarlyButNoProblemNeedsAllRuns() throws Exception {
        String shop = "shared: [stock]\nactions:\n  - {name: last, request: POST /last, touches: [stock]}\n";
        String rules = RULES + "  - {name: left, kind: value, table: stock, columns: [have]}\n";
        sql("update stock set have = 1 where product_id = 2");
        check(shop, rules, 25, place());
        assertTrue(said.contains("stopped after 10 of 25 runs, because the same problem came 3 times or more"), said);
        assertTrue(said.contains("in 10 of 10 runs") && said.contains("10 of 10 runs overlapped"), said);
        fixed = true;
        sql("update stock set have = 1 where product_id = 2");
        check(shop, rules, 25, place());
        assertFalse(said.contains("stopped after"), said);
        assertTrue(said.contains(" of 25 runs overlapped"), said);
    }

    @Test
    void filesOfTheAppGoBackToo() throws Exception {
        String shop = "shared: [stock]\npairs: [{first: count, second: wish, customers: 2}]\nactions:\n  - {name: count, request: POST /count}\n  - {name: wish, request: POST /wish}\n";
        Path copy = Files.createDirectories(dir.resolve("copy"));
        check(shop, RULES, 6, place());
        assertTrue(said.contains("NOT RELIABLE: the same order gave different results"), said);
        Files.delete(copy.resolve("count.txt"));
        check(shop, RULES, 6, new PlaceWithFiles(place(), copy, dir.resolve("beside"), () -> List.of(db)));
        assertFalse(said.contains("NOT RELIABLE:"), said);
        assertTrue(said.contains("count + wish (two customers): "), said);
        assertTrue(said.contains("Put back before every try: the database, and files in: the top folder."), said);
        assertTrue(said.contains("What the app keeps in its own memory can't be put back."), said);
    }
}
