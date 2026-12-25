package com.proofix.runner.polyglot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Language, framework, database, start and test command of a Python, Node or Go app, and the sentence shown for a yes. */
class DetectTheAppTest {

    static final String PY = System.getProperty("os.name").toLowerCase().contains("win") ? "python" : "python3";

    @TempDir
    Path dir;

    private void file(String name, String text) throws IOException {
        Path p = dir.resolve(name);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    private RepoAnalysis analyze() throws IOException {
        return PolyglotAnalyzer.analyze(dir);
    }

    @Test
    void flaskWithPsycopg2() throws IOException {
        file("requirements.txt", "flask==3.1.2\npsycopg2-binary==2.9.9\n");
        file("app.py", "import psycopg2\nfrom flask import Flask\napp = Flask(__name__)\n"
                + "conn = dict(host='db', port=5432)\n@app.route('/people/')\ndef people(): return []\n");
        file("test_app.py", "def test_x(): pass\n");
        RepoAnalysis a = analyze();
        assertEquals("Python app, Flask, 1 page (from code, may be incomplete), PostgreSQL (psycopg2). Start with: " + PY
                + " -m flask --app app run --host 127.0.0.1 --port 5000 --no-reload --no-debugger. Tests: " + PY
                + " -m pytest. OK?", a.summary());
        assertEquals("/people/", a.endpoints().get(0).path(), "the slash is part of the page's address");
    }

    /** Found on CTFd: a Flask app with a manage.py, its port in .flaskenv, and SQLite unless told otherwise. */
    @Test
    void aFlaskAppWithAManagePyIsNotDjango() throws IOException {
        file("requirements.txt", "flask==2.1.3\nflask-sqlalchemy==2.5.1\npymysql==1.1.1\n");
        file("manage.py", "from flask.cli import FlaskGroup\nfrom board import create_app\ncli = FlaskGroup(create_app())\n");
        file("wsgi.py", "from board import create_app\napp = create_app()\n");
        file(".flaskenv", "FLASK_ENV=development\nFLASK_RUN_PORT=4000\n");
        file("board/__init__.py", "from flask import Flask\ndef create_app():\n    return Flask(__name__)\n");
        file("board/config.py", "url = f\"sqlite:///{folder}/board.db\"\n");
        file("tests/test_board.py", "def test_x(): pass\n");
        RepoAnalysis a = analyze();
        assertEquals("flask", a.primaryFramework());
        assertTrue(a.startCommandDisplay().contains("-m flask --app wsgi run --host 127.0.0.1 --port 4000"), a.startCommandDisplay());
        assertTrue(a.database().name().contains("SQLite"), a.database().plain());
        assertTrue(a.testCommand().endsWith("-m pytest"), a.testCommand());

        file("manage.py", "import os\nos.environ.setdefault('DJANGO_SETTINGS_MODULE', 'x.settings')\n");
        assertEquals("django", analyze().primaryFramework(), "Django beside Flask packages");
    }

    /** Found on dribdat: the file made for starting has a name of its own, and Flask can't use init_app(). */
    @Test
    void theFileThatMakesTheAppIsStarted() throws IOException {
        file("requirements.txt", "flask\n");
        file("autoapp.py", "from hack.app import init_app\nCONFIG = 1\n\napp = init_app(CONFIG)\n");
        file("hack/app.py", "from flask import Flask\ndef init_app(config):\n    app = Flask(__name__)\n    return app\n");
        assertTrue(analyze().startCommandDisplay().contains("--app autoapp run"), analyze().startCommandDisplay());
    }

    @Test
    void flaskFactoryInAPackageAndAnAppWithAnotherName() throws IOException {
        file("requirements.txt", "flask\nflask-sqlalchemy\npsycopg[binary]\n");
        file("shop/__init__.py", "from flask import Flask\ndef create_app():\n    app = Flask(__name__)\n    return app\n");
        RepoAnalysis a = analyze();
        assertTrue(a.startCommandDisplay().contains("--app shop run"), a.startCommandDisplay());
        assertEquals("PostgreSQL (psycopg, SQLAlchemy)", a.database().plain());
        assertEquals("", a.testCommand());
        assertTrue(a.summary().contains("Tests: none found"));

        file("server.py", "from flask import Flask\nweb = Flask(__name__)\nweb.run(port=5050)\n");
        assertTrue(analyze().startCommandDisplay().contains("--app server:web run --host 127.0.0.1 --port 5050"));
    }

    @Test
    void djangoInASubfolderStartsWithoutTheReloader() throws IOException {
        file("backend/requirements.txt", "Django>=5\npsycopg\n");
        file("backend/manage.py", "import os\n");
        file("backend/site1/settings.py", "DATABASES = {'default': {'ENGINE': 'django.db.backends.postgresql'}}\n");
        file("backend/site1/urls.py", "urlpatterns = [\n path('admin/', admin.site.urls),\n path('api/', include('people.urls')),\n path('people/', views.people),\n]\n");
        file("backend/people/tests.py", "");
        RepoAnalysis a = analyze();
        assertEquals("django", a.primaryFramework());
        assertEquals("backend", a.appPath());
        assertEquals(PY + " manage.py runserver 127.0.0.1:8000 --noreload", a.startCommandDisplay());
        assertEquals(PY + " manage.py test", a.testCommand());
        assertEquals("PostgreSQL (Django ORM)", a.database().plain());
        assertEquals(List.of("GET /people/"), a.endpoints().stream().map(PolyglotEndpoint::display).toList(),
                "include() and the admin site are not pages");
    }

    @Test
    void appsWithoutARequirementsFile() throws IOException {
        file("manage.py", "import os\n");
        file("site1/urls.py", "urlpatterns = [path('a/', v.a), path('b/', v.b)]\n");
        RepoAnalysis a = analyze();
        assertEquals("django", a.primaryFramework());
        assertEquals(PY + " manage.py runserver 127.0.0.1:8000 --noreload", a.startCommandDisplay());
        assertEquals(2, a.endpoints().size(), "two pages on one line");
    }

    @Test
    void theAppsOwnVirtualEnvironmentIsUsed() throws IOException {
        file("requirements.txt", "flask\n");
        file("app.py", "from flask import Flask\napp = Flask(__name__)\n");
        String exe = PY.equals("python") ? ".venv/Scripts/python.exe" : ".venv/bin/python";
        file(".venv/pyvenv.cfg", "");
        file(exe, "");
        assertTrue(analyze().startCommandDisplay().startsWith(exe + " -m flask"), analyze().startCommandDisplay());
    }

    @Test
    void nodeDatabasesAndTests() throws IOException {
        file("package.json", "{\"scripts\":{\"dev\":\"node server.js\",\"test\":\"node --test\"},"
                + "\"dependencies\":{\"express\":\"5\",\"@prisma/client\":\"6\"}}");
        file("prisma/schema.prisma", "datasource db {\n  provider = \"postgresql\"\n}\n");
        file("server.js", "const pool = {port: 5432};\napp.get('/people', f);\napp.listen(3100);\n");
        RepoAnalysis a = analyze();
        assertEquals("Node app, Express, 1 page (from code, may be incomplete), PostgreSQL (Prisma). Start with: npm run dev. "
                + "Tests: npm test. OK?", a.summary());
        assertEquals(3100, a.defaultPort(), "the database's port is not the app's");

        assertEquals("PostgreSQL (pg, Sequelize)", DatabaseUse.node("{\"dependencies\":{\"pg\":\"8\",\"sequelize\":\"6\"}}", "").plain());
        assertEquals("PostgreSQL (pg, TypeORM)", DatabaseUse.node("{\"dependencies\":{\"pg\":\"8\",\"typeorm\":\"0\"}}", "").plain());
        assertEquals("database not recognised (uses Sequelize)", DatabaseUse.node("{\"dependencies\":{\"sequelize\":\"6\"}}", "").plain());
    }

    @Test
    void npmsPlaceholderTestIsNotATest() throws IOException {
        file("package.json", "{\"scripts\":{\"start\":\"node a.js\",\"test\":\"echo \\\"Error: no test specified\\\" && exit 1\"}}");
        file("a.js", "");
        assertEquals("", analyze().testCommand());
    }

    @Test
    void goMainInCmdAndItsDatabase() throws IOException {
        file("go.mod", "module x\nrequire (\n gorm.io/gorm v1\n gorm.io/driver/postgres v1\n)\n");
        file("cmd/api/main.go", "package main\nfunc main() { http.HandleFunc(\"/people\", h); http.ListenAndServe(\":9091\", nil) }\n");
        file("cmd/api/main_test.go", "package main\n");
        RepoAnalysis a = analyze();
        assertEquals("Go app, net/http, 1 page (from code, may be incomplete), PostgreSQL (GORM). Start with: go run ./cmd/api. "
                + "Tests: go test ./.... OK?", a.summary());
        assertEquals(9091, a.defaultPort());
        assertEquals("PostgreSQL (pgx)", DatabaseUse.go("github.com/jackc/pgx/v5 v5").plain());
        assertEquals("PostgreSQL (database/sql (lib/pq))", DatabaseUse.go("github.com/lib/pq v1").plain());
        assertEquals("no database recognised", DatabaseUse.go("").plain());
    }

    @Test
    void javaKeepsItsOwnFlow() throws IOException {
        file("pom.xml", "<project><artifactId>spring-boot-starter-web</artifactId></project>");
        RepoAnalysis a = analyze();
        assertEquals("", a.summary());
        assertFalse(a.endpoints().stream().anyMatch(e -> e.path().length() > 1 && e.path().endsWith("/")));
    }
}
