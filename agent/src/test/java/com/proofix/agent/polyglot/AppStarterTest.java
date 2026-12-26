package com.proofix.agent.polyglot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.polyglot.PolyglotAnalyzer;
import com.proofix.runner.polyglot.PolyglotEndpoint;
import com.proofix.runner.polyglot.RepoAnalysis;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Starting a Python app: one process, a plain reason when it fails, and the running app's own page list. */
class AppStarterTest {

    @TempDir
    Path dir;

    // --- one process ---

    @Test
    void theReloaderIsAlwaysOff() {
        assertEquals(List.of("python", "manage.py", "runserver", "127.0.0.1:8000", "--noreload"),
                SafeStart.withoutReloader(List.of("python", "manage.py", "runserver", "127.0.0.1:8000")).words());
        assertNull(SafeStart.withoutReloader(List.of("python", "manage.py", "runserver", "--noreload")).note());
        assertEquals(List.of("python", "-m", "flask", "--app", "x", "run", "--no-reload", "--port", "5000"),
                SafeStart.withoutReloader(List.of("python", "-m", "flask", "--app", "x", "--debug", "run", "--reload", "--port", "5000")).words());
        List<String> other = List.of("python", "app.py");
        assertEquals(other, SafeStart.withoutReloader(other).words());
        assertEquals("0", SafeStart.env("flask").get("FLASK_DEBUG"));
    }

    @Test
    void ginsOwnPageListHasTheWholeAddresses() {
        List<PolyglotEndpoint> code = List.of(new PolyglotEndpoint("GET", "/:slug", "articles/routers.go", 34, "gin", "ArticleRetrieve"),
                new PolyglotEndpoint("GET", "/", "a.go", 1, "gin", "List"), new PolyglotEndpoint("GET", "/", "b.go", 2, "gin", "List"));
        java.util.Map<String, String> told = new java.util.LinkedHashMap<>();
        told.put("GET /api/articles/:slug", "example.com/x/articles.ArticleRetrieve");
        told.put("GET /api/tags", "example.com/x/articles.List");
        told.put("GET /api/tags/", "example.com/x/articles.List");
        assertEquals(List.of(new PolyglotEndpoint("GET", "/api/articles/:slug", "articles/routers.go", 34, "gin", "ArticleRetrieve"),
                new PolyglotEndpoint("GET", "/api/tags", "", 0, "gin", "List")), AppStarter.ginPages(told, code));
    }

    // --- why it did not start ---

    private static String cause(String... lines) {
        return StartFailure.likelyCause(List.of(lines));
    }

    @Test
    void knownFailuresAreNamedInPlainWords() {
        assertTrue(cause("Traceback", "ModuleNotFoundError: No module named 'flask_login'").startsWith("Missing package: Python can't find \"flask_login\""));
        assertTrue(cause("ModuleNotFoundError: No module named 'site1.nope'").contains("that name is wrong"));
        assertTrue(cause("Error: Cannot find module 'express'", "Require stack:").contains("npm install"));
        assertTrue(cause("django.core.exceptions.ImproperlyConfigured: Error loading psycopg2 or psycopg module").startsWith("Missing package"));
        assertTrue(cause("connection to server at \"127.0.0.1\", port 5999 failed: Connection refused", "\tIs the server running?").startsWith("Database not reachable"));
        assertTrue(cause("Error: connect ECONNREFUSED 127.0.0.1:5432").startsWith("Database not reachable"));
        assertTrue(cause("psycopg2.OperationalError: FATAL:  password authentication failed for user \"u\"").startsWith("The database refused the login"));
        assertTrue(cause("sqlalchemy.exc.OperationalError: (sqlite3.OperationalError) no such table: people").startsWith("Migrations not run"));
        assertTrue(cause("psycopg.errors.UndefinedTable: relation \"people\" does not exist").startsWith("Migrations not run"));
        assertTrue(cause("Error: Cannot find module 'C:\\\\apps\\\\shop\\\\install\\\\loader.js'").startsWith("Node can't find the file loader.js"));
        assertTrue(cause("Error: Cannot find module '/srv/shop/dist/main.js'").startsWith("Node can't find the file main.js"));
        assertEquals(4567, StartFailure.saysPort("info: now listening on: \u001b[33m0.0.0.0:4567\u001b[39m"));
        assertEquals(4000, StartFailure.saysPort("Server running at http://localhost:4000/"));
        assertEquals(3000, StartFailure.saysPort("server up on port 3000"));
        assertEquals(-1, StartFailure.saysPort("Debugger listening on ws://127.0.0.1:9229/abc"));
        assertEquals(-1, StartFailure.saysPort("connected to database at 127.0.0.1:5432"));
        assertTrue(cause("# runtime/cgo", "cc1.exe: sorry, unimplemented: 64-bit mode not compiled in").contains("64-bit gcc"));
        assertTrue(cause("cgo: C compiler \"gcc\" not found: exec: \"gcc\": executable file not found in %PATH%").contains("none was found"));
        assertTrue(cause("General error during conversion: Unsupported class file major version 65").contains("too old for Java 21"));
        assertTrue(cause("[ERROR] Fatal error compiling: error: release version 25 not supported").contains("version 25"));
        assertTrue(cause("Address already in use").contains("port"));
        assertNull(cause("something nobody has seen before"), "an unknown message is never guessed");
        assertNull(cause("KeyError: 'name'"), "a KeyError that has nothing to do with the environment is not a setting");
    }

    @Test
    void aSettingDevBuddyHidesIsExplained() {
        String c = cause("  File \"<frozen os>\", line 679, in __getitem__", "    x = os.environ['APP_SECRET_KEY']", "KeyError: 'APP_SECRET_KEY'");
        assertTrue(c.startsWith("Missing setting: APP_SECRET_KEY"), c);
        assertTrue(c.contains("DevBuddy doesn't pass"), c);
        assertFalse(cause("os.environ['REGION']", "KeyError: 'REGION'").contains("DevBuddy doesn't pass"));
    }

    @Test
    void theLastLinesHideSecrets() {
        String t = StartFailure.text("App exited", List.of("url postgresql://me:canary1@127.0.0.1/x", "DB_PASSWORD=canary2", "api_key: 'canary3'", "KeyError: 'SECRET_KEY'"));
        assertFalse(t.contains("canary"), t);
        assertTrue(t.contains("KeyError: 'SECRET_KEY'"), "the name of a missing setting stays");
        assertEquals(StartFailure.LAST_LINES, StartFailure.lastLines(Stream.iterate(0, i -> i + 1).limit(40).map(String::valueOf).toList()).size());
    }

    // --- login ---

    @Test
    void loginRedirectsAreRecognised() {
        assertTrue(LoginGate.asksForLogin(302, "/accounts/login/?next=/people/"));
        assertTrue(LoginGate.asksForLogin(303, "http://127.0.0.1:5000/sign-in"));
        assertTrue(LoginGate.asksForLogin(401, null));
        assertTrue(LoginGate.asksForLogin(403, null));
        assertFalse(LoginGate.asksForLogin(301, "/people/"));
        assertFalse(LoginGate.asksForLogin(302, "/blogging/"));
        assertFalse(LoginGate.asksForLogin(302, "/people/?from=login"));
        assertFalse(LoginGate.asksForLogin(200, null));
        assertEquals("/accounts/login/?next=/a&b=1", LoginGate.address(302, "/accounts/login/?next=/a&b=1", ""));
        assertNull(LoginGate.address(401, null, ""));
    }

    // --- the page list ---

    @Test
    void pagesKeepTheirMethodsAndTheirPlaceInTheCode() throws Exception {
        PageLister.Listing l = PageLister.read(new ObjectMapper().readTree("""
                {"pages":[{"methods":["GET","DELETE"],"path":"/people/<int:id>/","name":"v.person"},
                          {"methods":["GET"],"path":"/people/<int:id>/","name":"v.second"}],
                 "leftOut":1,"rows":{"tables":2,"largest":3}}"""), "django",
                List.of(new PolyglotEndpoint("GET", "/people/<int:id>/", "app/urls.py", 7, "django", "x")));
        assertEquals(List.of("DELETE /people/<int:id>/", "GET /people/<int:id>/"), l.pages().stream().map(PolyglotEndpoint::display).toList());
        assertEquals("v.person", l.pages().get(1).handler(), "the app answers with its first match");
        assertEquals("app/urls.py", l.pages().get(1).file());
        assertTrue(AppStarter.rowsNote(l.rows()).contains("very few rows (largest table: 3)"));
        assertNull(AppStarter.rowsNote(new PageLister.Rows(2, 1000)));
        assertNull(AppStarter.rowsNote(null), "not allowed, so not counted and nothing claimed");
    }

    // --- found on dribdat, pretalx and wger, which did not start ---

    @Test
    void theCommandsPortCanBeReadAndChanged() {
        List<String> django = List.of("python", "src/manage.py", "runserver", "127.0.0.1:8000", "--noreload");
        assertEquals(8000, SafeStart.port(django));
        assertEquals("127.0.0.1:8123", SafeStart.withPort(django, 8123).get(3));
        assertEquals(8001, SafeStart.port(List.of("python", "manage.py", "runserver", "8001")));
        assertEquals(-1, SafeStart.port(List.of("python", "manage.py", "runserver", "--noreload")));
        assertEquals(List.of("flask", "run", "--port=81"), SafeStart.withPort(List.of("flask", "run", "--port=5000"), 81));
        assertEquals(5000, SafeStart.port(List.of("python", "-m", "flask", "run", "--host", "127.0.0.1", "--port", "5000")));
        assertEquals(-1, SafeStart.port(List.of("python", "app.py", "8000")), "not known to be a port");
    }

    @Test
    void settingsBeforeACommandAreNotItsProgram() throws Exception {
        var s = com.proofix.agent.app.CommandWords.settings(com.proofix.agent.app.CommandWords.split("A=1 B_C=\"x y\" python manage.py test k=v"));
        assertEquals(java.util.Map.of("A", "1", "B_C", "x y"), s.settings());
        assertEquals(List.of("python", "manage.py", "test", "k=v"), s.words());
        assertEquals("A=1 \"B_C=x y\"", AppStarter.line(s.prefix()));
    }

    @Test
    void developmentSettingsAreNamedNotChosen() throws Exception {
        Files.writeString(dir.resolve("manage.py"), "os.environ.setdefault('DJANGO_SETTINGS_MODULE', 'settings.main')\n");
        Files.createDirectories(dir.resolve("settings"));
        for (String n : List.of("__init__", "main", "local_dev", "ci", "device")) Files.writeString(dir.resolve("settings/" + n + ".py"), "");
        assertEquals(List.of("settings.local_dev"), DjangoSettings.forDevelopment(dir.resolve("manage.py")));
        var plain = com.proofix.agent.app.CommandWords.settings(List.of("python", "manage.py", "runserver"));
        assertTrue(AppStarter.otherSettings(dir, plain).endsWith("start with: DJANGO_SETTINGS_MODULE=settings.local_dev python manage.py runserver"));
        assertNull(AppStarter.otherSettings(dir, com.proofix.agent.app.CommandWords.settings(List.of("DJANGO_SETTINGS_MODULE=x", "python", "manage.py", "runserver"))));

        Files.writeString(dir.resolve("manage.py"), "os.environ.setdefault(\"DJANGO_SETTINGS_MODULE\", \"site1.settings\")\n");
        Files.createDirectories(dir.resolve("site1"));
        for (String n : List.of("settings", "settings_dev", "local_views")) Files.writeString(dir.resolve("site1/" + n + ".py"), "");
        assertEquals(List.of("site1.settings_dev"), DjangoSettings.forDevelopment(dir.resolve("manage.py")));
    }

    @Test
    void theAppIsTakenFromTheConfirmedCommand() {
        SafeStart.FlaskApp named = SafeStart.flaskApp(List.of("python", "-m", "flask", "--app", "shop:web", "run", "--port", "4000"));
        assertEquals(List.of("python", "-m", "flask", "run", "--port", "4000"), named.words(), "Flask before 2.2 has no --app");
        assertEquals(java.util.Map.of("FLASK_APP", "shop:web"), named.env());
        assertEquals(java.util.Map.of("FLASK_APP", "shop"), SafeStart.flaskApp(List.of("flask", "--app=shop", "run")).env());
        assertEquals(java.util.Map.of(), SafeStart.flaskApp(List.of("python", "srv.py", "--app", "x", "run")).env(), "not Flask's own command");
        assertEquals("flask", SafeStart.framework(List.of("python", "-m", "flask", "run"), "django"), "the command says more than the code");
        assertEquals("django", SafeStart.framework(List.of("python", "manage.py", "runserver"), "flask"));
        assertEquals("flask", SafeStart.framework(List.of("python", "manage.py", "serve"), "flask"));
        assertEquals("web:site", PageLister.flaskTarget(List.of("python", "-m", "flask", "--app", "web:site", "run")));
        assertEquals("web", PageLister.flaskTarget(List.of("flask", "--app=web", "run")));
        assertEquals("srv.py", PageLister.flaskTarget(List.of("python", "srv.py")));
        assertEquals("", PageLister.flaskTarget(List.of("python", "-m", "flask", "run")));
    }

    // --- found on django-oscar: with waitress DevBuddy knew 9 of its pages and no login ---

    @Test
    void theModuleAServerLoadsIsRead() {
        assertEquals("shop.wsgi", PageLister.serverModule(List.of("waitress-serve", "--listen=127.0.0.1:8000", "shop.wsgi:application")));
        assertEquals("wsgi", PageLister.serverModule(List.of("py", "-m", "waitress", "--listen", "localhost:8000", "wsgi:application")));
        assertEquals("shop.wsgi", PageLister.serverModule(List.of("gunicorn", "-b", "127.0.0.1:8000", "-k", "gthread", "shop.wsgi", "--workers", "4")));
        assertEquals("shop.asgi", PageLister.serverModule(List.of("uvicorn", "shop.asgi:application", "--port", "8000")));
        assertEquals("shop.app", PageLister.serverModule(List.of("waitress-serve", "--call", "shop.app:make")));
        assertNull(PageLister.serverModule(List.of("python", "manage.py", "runserver", "127.0.0.1:8000")));
        assertNull(PageLister.serverModule(List.of("python", "serve.py")));
        assertEquals("site", PageLister.serverFolder(List.of("gunicorn", "--chdir", "site", "wsgi")));
        assertEquals("site", PageLister.serverFolder(List.of("uvicorn", "--app-dir=site", "asgi:application")));
        assertEquals("", PageLister.serverFolder(List.of("gunicorn", "wsgi")));
    }

    /** A stand-in for the Django package: only what the page list needs. */
    private Path djangoShop(String folder) throws Exception {
        Path app = Files.createDirectories(dir.resolve("shop"));
        Files.createDirectories(app.resolve("django"));
        Files.createDirectories(app.resolve(folder));
        Files.writeString(app.resolve("django/__init__.py"), "import os\ndef setup(): assert os.environ['DJANGO_SETTINGS_MODULE'] == 'shop_settings'\n");
        Files.writeString(app.resolve("django/urls.py"), """
                class P:
                    def __init__(self, text): self.pattern, self.callback = text, lambda request: None
                class Resolver: url_patterns = [P("orders/"), P("orders/<int:id>/")]
                def get_resolver(): return Resolver
                """);
        Files.writeString(app.resolve(folder + "/wsgi.py"), "import os\nos.environ['DJANGO_SETTINGS_MODULE'] = 'shop_settings'\napplication = None\n");
        Files.writeString(app.resolve(folder + "/manage.py"), "os.environ.setdefault('DJANGO_SETTINGS_MODULE', 'shop_settings')\n");
        return app;
    }

    private PageLister.Listing list(Path app, List<String> known, String... start) {
        java.util.Map<String, String> env = new java.util.HashMap<>(System.getenv());
        env.remove("DJANGO_SETTINGS_MODULE");
        env.put("PYTHONPATH", app.toString());
        return PageLister.list(List.of(start), python(), known, "django", app, env, false, dir.resolve("tools"), List.of());
    }

    @Test
    void aServerCommandGivesTheWholePageList() throws Exception {
        needFlask(); // any Python will do
        Path app = djangoShop("sandbox");
        List<String> all = List.of("GET /orders/", "GET /orders/<int:id>/");
        List<String> manage = List.of("python", "sandbox/manage.py", "runserver");
        for (List<String> start : List.of(manage, List.of("waitress-serve", "sandbox.wsgi:application"),
                List.of("gunicorn", "--chdir", "sandbox", "wsgi"), List.of("python", "serve.py"))) {
            PageLister.Listing l = list(app, manage, start.toArray(String[]::new));
            assertNull(l.why(), start + ": " + l.why());
            assertEquals(all, l.pages().stream().map(PolyglotEndpoint::display).toList(), start.toString());
        }
    }

    /** Found on django-oscar: the copies of a proof ran the old code, because "PYTHONPATH=src" was lost. */
    @Test
    void theCommandsOwnPythonPathIsKeptWithTracingOn() {
        String sep = java.io.File.pathSeparator;
        java.util.Map<String, String> tracing = java.util.Map.of("PYTHONPATH", "boot" + sep + "system");
        assertEquals("boot" + sep + "src", AppStarter.pathAfterBoot(tracing, java.util.Map.of("PYTHONPATH", "src")).get("PYTHONPATH"));
        assertEquals("boot" + sep + "system", AppStarter.pathAfterBoot(tracing, java.util.Map.of("A", "1")).get("PYTHONPATH"));
    }

    // --- a real Flask app (skipped where Flask is not installed) ---

    private static String python() {
        return System.getProperty("os.name").toLowerCase().contains("win") ? "python" : "python3";
    }

    private static void needFlask() {
        boolean there = false;
        try {
            Process p = new ProcessBuilder(python(), "-c", "import flask").redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            there = p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            // no Python here
        }
        assumeTrue(there, "Flask is not installed");
    }

    @Test
    void aCommandThatEndsAtOnceIsExplainedAndRunOnlyOnce() throws Exception {
        boolean windows = java.io.File.separatorChar == '\\';
        Path app = Files.createDirectories(dir.resolve("quick"));
        Files.writeString(app.resolve("go.mod"), "module quick\n");
        Path script = Files.writeString(app.resolve(windows ? "run.cmd" : "run"), windows ? "@echo started>>runs.txt\r\n@exit /b 0\r\n" : "#!/bin/sh\necho started >> runs.txt\n");
        script.toFile().setExecutable(true);
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        try (PolyglotRepoService svc = new PolyglotRepoService(dir.resolve("devbuddy"))) {
            AppStarter.Started s = AppStarter.start(svc, PolyglotAnalyzer.analyze(app), "./run", "http://127.0.0.1:" + port, "/", false, l -> { });
            assertTrue(s.failure().startsWith(AppStarter.ENDED_AT_ONCE), s.failure());
        }
        assertEquals(1, Files.readAllLines(app.resolve("runs.txt")).size());
    }

    private AppStarter.Started start(String code, boolean countRows) throws Exception {
        Path app = Files.createDirectories(dir.resolve("app"));
        Files.writeString(app.resolve("requirements.txt"), "flask\n");
        Files.writeString(app.resolve("app.py"), code);
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        RepoAnalysis a = PolyglotAnalyzer.analyze(app);
        try (PolyglotRepoService svc = new PolyglotRepoService(dir.resolve("devbuddy"))) {
            return AppStarter.start(svc, a, a.startCommandDisplay().replace("5000", String.valueOf(port)),
                    "http://127.0.0.1:" + port, "/", countRows, null);
        }
    }

    @Test
    void aRunningFlaskAppListsItsOwnPages() throws Exception {
        needFlask();
        // two pages no pattern can find: one added in a loop, one under a blueprint's prefix
        AppStarter.Started s = start("""
                from flask import Flask, Blueprint
                app = Flask(__name__)
                bp = Blueprint("b", __name__)
                @bp.route("/list/", methods=["GET", "POST"])
                def rows(): return "x"
                app.register_blueprint(bp, url_prefix="/people")
                for n in ("one",):
                    app.add_url_rule("/" + n, n, lambda: "x")
                """, false);
        assertNull(s.failure());
        assertEquals(RepoAnalysis.FROM_RUNNING_APP, s.analysis().pagesFrom(), String.valueOf(s.notes()));
        assertEquals(List.of("GET /one", "GET /people/list/", "POST /people/list/"),
                s.analysis().endpoints().stream().map(PolyglotEndpoint::display).toList());
        try (Stream<Path> files = Files.list(dir.resolve("app"))) {
            assertEquals(List.of("app.py", "requirements.txt"),
                    files.map(f -> f.getFileName().toString()).filter(f -> !f.equals("__pycache__")).sorted().toList(),
                    "DevBuddy adds no file to the app's folder");
        }
    }

    @Test
    void anAppThatFailsSaysWhy() throws Exception {
        needFlask();
        AppStarter.Started s = start("import no_such_package_here\nfrom flask import Flask\napp = Flask(__name__)\n", false);
        assertFalse(s.app().ready());
        assertTrue(s.failure().contains("Missing package: Python can't find \"no_such_package_here\""), s.failure());
        assertTrue(s.failure().contains("Last lines from the app:"), s.failure());
        assertEquals(RepoAnalysis.FROM_CODE, s.analysis().pagesFrom());
    }
}
