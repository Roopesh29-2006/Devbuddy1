"""Runs in the app's folder, with the app's own database driver: SafeBuddy has none.

Reads the tables and the rights of the app's user, and changes nothing. The same as data/ask.ts, for Python apps.
"""
import json
import os
import re
import sys
from urllib.parse import unquote, urlsplit

URL = re.sub(r"^(\w+)\+\w+:", r"\1:", os.environ["SAFEBUDDY_DATABASE"])
ROWS = int(os.environ.get("SAFEBUDDY_ROWS", "500"))


def driver(names):
    for name in names:
        try:
            return name, __import__(name)
        except ImportError:
            pass
    raise RuntimeError("the app has none of these database drivers: " + ", ".join(names))


def connect():
    at = urlsplit(URL)
    if at.scheme in ("mysql", "mariadb"):
        name, module = driver(["pymysql", "MySQLdb"])
        settings = {"host": at.hostname, "port": at.port or 3306, "user": unquote(at.username or ""), "password": unquote(at.password or "")}
        settings["database" if name == "pymysql" else "db"] = at.path.lstrip("/")
        return module.connect(**settings), True
    _, module = driver(["psycopg2", "psycopg"])
    return module.connect(re.sub(r"^postgres:", "postgresql:", URL)), False


def rights(ask, mysql):
    if mysql:
        everywhere = [str(g[0]) for g in ask("SHOW GRANTS") if " ON *.*" in str(g[0])]
        wanted = ["ALL PRIVILEGES", "SUPER", "CREATE USER", "SHUTDOWN", "FILE"]
        return {"name": str(ask("SELECT CURRENT_USER()")[0][0]), "admin": [r for r in wanted if any(re.search(r"\b%s\b" % r, g) for g in everywhere)]}
    me = ask("SELECT rolname, rolsuper, rolcreaterole, rolcreatedb, rolbypassrls FROM pg_roles WHERE rolname = current_user")[0]
    names = ["superuser", "may create users", "may create databases", "ignores row security"]
    return {"name": me[0], "admin": [n for n, has in zip(names, me[1:]) if has]}


def look():
    db, mysql = connect()
    try:
        cursor = db.cursor()

        def ask(sql):
            cursor.execute(sql)
            return cursor.fetchall()

        def q(name):
            return "`%s`" % name.replace("`", "``") if mysql else '"%s"' % name.replace('"', '""')

        where = "table_schema = DATABASE()" if mysql else "table_schema NOT IN ('pg_catalog', 'information_schema')"
        found = ask("SELECT table_schema, table_name, column_name, data_type FROM information_schema.columns WHERE %s ORDER BY table_name, ordinal_position" % where)
        count, columns = {}, []
        for schema, table, column, kind in found:
            place = "%s.%s" % (q(schema), q(table))
            if table not in count:
                count[table] = int(ask("SELECT COUNT(*) FROM (SELECT 1 FROM %s LIMIT %d) AS some_rows" % (place, ROWS))[0][0])
            if not re.search("char|text|int|numeric|decimal|json", str(kind), re.I):
                continue
            values = ask("SELECT CAST(%s AS %s) FROM %s WHERE %s IS NOT NULL LIMIT %d" % (q(column), "CHAR" if mysql else "TEXT", place, q(column), ROWS))
            columns.append({"table": table, "column": column, "values": [str(v[0]) for v in values]})
        return {"columns": columns, "rows": count, "user": rights(ask, mysql)}
    finally:
        db.close()


try:
    said = look()
except Exception as e:  # the reason belongs into the report, without the password
    said = {"error": re.sub(r"//[^@\s]*@", "//<hidden>@", str(e)).strip()}
sys.stdout.write("\nSAFEBUDDY" + json.dumps(said) + "\n")
