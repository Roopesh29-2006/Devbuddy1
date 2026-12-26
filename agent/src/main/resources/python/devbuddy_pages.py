"""Lists the pages (routes) of a Flask or Django app, and optionally how full its database is.

DevBuddy runs this from its own folder, with the app's own Python and in the app's folder. It loads the
app the way "flask routes" or "manage.py" does and writes one JSON file for DevBuddy. It changes nothing.

  devbuddy_pages.py flask  <app or "">    <out.json> pages|rows
  devbuddy_pages.py django <manage.py>    <out.json> pages|rows
  devbuddy_pages.py django-server <module> <out.json> pages|rows    (the module waitress or gunicorn loads)
"""
import json
import os
import re
import sys

TABLE_LIMIT = 60
ROW_LIMIT = 1000
OWN_TABLES = ("django_", "auth_", "alembic_", "sqlite_", "spatial_ref_sys")
VERBS = ("GET", "POST", "PUT", "PATCH", "DELETE")


# --- Flask -------------------------------------------------------------------------------------

def flask_app(target):
    os.environ["FLASK_RUN_FROM_CLI"] = "true"  # app.run() at the end of a file does nothing, as under "flask"
    from flask.cli import ScriptInfo, load_dotenv
    load_dotenv()  # .env and .flaskenv, as "flask run" does
    return ScriptInfo(app_import_path=target or os.environ.get("FLASK_APP")).load_app()


def flask_pages(app):
    pages, left_out = [], 0
    for rule in app.url_map.iter_rules():
        if rule.endpoint == "static" or rule.endpoint.endswith(".static"):
            left_out += 1
            continue
        if getattr(rule, "build_only", False) or getattr(rule, "websocket", False):
            continue
        methods = [v for v in VERBS if v in (rule.methods or ("GET",))]
        pages.append({"methods": methods, "path": rule.rule, "name": rule.endpoint})
    return pages, left_out


# --- Django ------------------------------------------------------------------------------------

def django_setup(manage_py):
    if manage_py:
        sys.path.insert(0, os.path.dirname(os.path.abspath(manage_py)))
        if not os.environ.get("DJANGO_SETTINGS_MODULE"):
            with open(manage_py, encoding="utf-8") as f:
                m = re.search(r"DJANGO_SETTINGS_MODULE['\"]\s*,\s*['\"]([\w.]+)", f.read())
            if m:
                os.environ["DJANGO_SETTINGS_MODULE"] = m.group(1)
    import django
    django.setup()


def django_server_setup(module):
    import importlib
    importlib.import_module(module)
    import django
    django.setup()  # does nothing when the module did it


def django_pages():
    from django.urls import get_resolver
    pages, left_out = [], [0]

    def walk(patterns, prefix):
        for p in patterns:
            text = prefix + django_text(p.pattern)
            if hasattr(p, "url_patterns"):  # include() and routers
                if getattr(p, "app_name", None) in ("admin", "djdt"):
                    left_out[0] += 1
                    continue
                walk(p.url_patterns, text)
            elif re.search(r"<drf_format_suffix\w*:format>|\.<format>/?$", text):  # REST framework's second address of a page
                continue
            else:
                pages.append({"methods": django_methods(p.callback), "path": "/" + text.lstrip("/"),
                              "name": getattr(p, "lookup_str", "") or ""})

    walk(get_resolver().url_patterns, "")
    return pages, left_out[0]


def django_text(pattern):
    return readable(str(pattern))


def spans(group):
    """Whether a group of a regular expression can take a "/", so more than one part of an address."""
    without = re.sub(r"\[\^[^\]]*\]", "", group)
    if any("/" not in c for c in re.findall(r"\[\^([^\]]*)\]", group)) or re.search(r"\\[SDW]", without):
        return True
    without = re.sub(r"\\.", "", without)
    return "/" in without or re.search(r"\.[*+{]", without) is not None


def readable(text):
    """The address part in readable form: a path() part as written, a re_path() part with <name> for its groups, and
    <path:name> for a group that takes any address below it."""
    if not re.search(r"[\\^$()?*+]", text):
        return text
    out, i = [], 0
    while i < len(text):
        c = text[i]
        if c == "(":
            depth, j = 0, i
            while j < len(text):
                if text[j] == "\\":
                    j += 1
                elif text[j] == "(":
                    depth += 1
                elif text[j] == ")":
                    depth -= 1
                    if depth == 0:
                        break
                j += 1
            group = text[i:j + 1]
            name = re.match(r"\(\?P<(\w+)>", group)
            if name:
                out.append(("<path:" if spans(group) else "<") + name.group(1) + ">")
            elif not group.startswith("(?"):
                out.append("<path:value>" if spans(group) else "<value>")
            i = j + 1
        elif c == "\\" and i + 1 < len(text):
            if text[i + 1] not in "AZbB":
                out.append(text[i + 1])
            i += 2
        else:
            if c not in "^$?*+":
                out.append(c)
            i += 1
    return "".join(out)


def django_methods(view):
    """The methods a view takes. A plain function that does not say is listed as GET, the only one DevBuddy sends."""
    actions = getattr(view, "actions", None)  # a REST framework viewset
    if actions:
        return [v for v in VERBS if v.lower() in actions]
    cls = getattr(view, "view_class", None) or getattr(view, "cls", None)
    if cls is not None:
        allowed = (getattr(view, "view_initkwargs", None) or {}).get("http_method_names", cls.http_method_names)
        allowed = [m.lower() for m in allowed]
        return [v for v in VERBS if v.lower() in allowed and hasattr(cls, v.lower())]
    seen = 0
    while view is not None and seen < 20:  # @require_http_methods, @require_POST, ... under other decorators
        code, cells = getattr(view, "__code__", None), getattr(view, "__closure__", None) or ()
        for name, cell in zip(code.co_freevars if code else (), cells):
            if name == "request_method_list":
                return [v for v in VERBS if v in cell.cell_contents]
        view, seen = getattr(view, "__wrapped__", None), seen + 1
    return ["GET"]


# --- Rows (only when the person allowed it): counts, read-only, never names or values ----------

def count_tables(names, run, quote):
    names = [n for n in names if not n.startswith(OWN_TABLES)]
    largest = 0
    for n in names[:TABLE_LIMIT]:
        largest = max(largest, run("SELECT COUNT(*) FROM (SELECT 1 FROM %s LIMIT %d) t" % (quote(n), ROW_LIMIT)))
        if largest >= ROW_LIMIT:
            break
    return {"tables": len(names), "largest": largest}


def django_rows():
    from django.db import connection
    with connection.cursor() as cur:
        if connection.vendor == "postgresql":
            cur.execute("SET default_transaction_read_only = on")
            cur.execute("SET statement_timeout = 5000")

        def run(sql):
            cur.execute(sql)
            return cur.fetchone()[0]

        return count_tables(connection.introspection.table_names(cur), run, connection.ops.quote_name)


def flask_rows(app):
    ext = app.extensions.get("sqlalchemy")
    if ext is not None:
        from sqlalchemy import inspect, text
        with app.app_context():
            engine = getattr(ext, "engine", None) or ext.db.engine
            with engine.connect() as con:
                if engine.dialect.name == "postgresql":
                    con.execute(text("SET TRANSACTION READ ONLY"))
                    con.execute(text("SET LOCAL statement_timeout = 5000"))
                return count_tables(inspect(engine).get_table_names(), lambda q: con.execute(text(q)).scalar(),
                                    engine.dialect.identifier_preparer.quote)
    url = app.config.get("DATABASE_URL") or os.environ.get("DATABASE_URL") or ""
    if not url.startswith(("postgres://", "postgresql://")):
        return {"error": "unknown"}
    try:
        import psycopg2 as pg
    except ImportError:
        import psycopg as pg
    con = pg.connect(url)
    try:
        cur = con.cursor()
        cur.execute("SET TRANSACTION READ ONLY")
        cur.execute("SET LOCAL statement_timeout = 5000")
        cur.execute("SELECT tablename FROM pg_tables WHERE schemaname = current_schema()")
        names = [r[0] for r in cur.fetchall()]

        def run(sql):
            cur.execute(sql)
            return cur.fetchone()[0]

        return count_tables(names, run, lambda n: '"' + n.replace('"', '""') + '"')
    finally:
        con.rollback()
        con.close()


def main():
    kind, target, out, what = sys.argv[1:5]
    sys.path[0] = os.getcwd()  # the app's folder instead of this script's
    if kind == "flask":
        app = flask_app(target)
        pages, left_out = flask_pages(app)
    else:
        app = None
        if kind == "django-server":
            django_server_setup(target)
        else:
            django_setup(target)
        pages, left_out = django_pages()
    result = {"pages": pages, "leftOut": left_out}
    if what == "rows":
        try:
            result["rows"] = flask_rows(app) if app is not None else django_rows()
        except Exception as e:  # the message may hold the database's address: only the kind of error
            result["rows"] = {"error": type(e).__name__}
    with open(out, "w", encoding="utf-8") as f:
        json.dump(result, f)


if __name__ == "__main__":
    code = 0
    try:
        main()
    except BaseException:
        import traceback
        traceback.print_exc()
        code = 1
    sys.stdout.flush()
    sys.stderr.flush()
    os._exit(code)  # do not wait for threads the app started
