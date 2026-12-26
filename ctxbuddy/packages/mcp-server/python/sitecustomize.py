"""Loaded into the user's Python app through PYTHONPATH for a few traced requests, after the load test.

For requests that carry the x-ctx-trace header it records how often each of the project's own
functions and each SQLite or psycopg query ran, and for how long. Function names and SQL without
its values are written; arguments, results and other requests are not touched. It uses
sys.monitoring, so it needs Python 3.12 or newer, and follows Flask, Starlette and FastAPI apps.
"""
import importlib.util
import json
import os
import re
import sys


def install(out, root):
    import contextvars
    import functools
    import threading
    import time

    current = contextvars.ContextVar("ctx_trace", default=None)
    lock = threading.Lock()
    clock = time.perf_counter
    # A project opened through a linked or shortened folder name can be loaded by its real one, as Flask does.
    bases = {os.path.normcase(p) + os.sep for p in (os.path.abspath(root), os.path.realpath(root))}
    files = {}
    running = {}  # frame -> (step, start time, the request's steps)

    def own(filename):
        """Path inside the project, or None for packages and anything outside it."""
        if filename not in files:
            full = os.path.abspath(filename)
            base = next((b for b in bases if os.path.normcase(full).startswith(b)), None)
            package = re.search(r"[\\/](?:site|dist)-packages[\\/]", full)
            files[filename] = full[len(base):].replace("\\", "/") if base and not package and filename[:1] != "<" else None
        return files[filename]

    def begin(steps, name, file, count=1):
        with lock:
            step = steps.setdefault((file, name), {"name": name, "count": 0, "totalMs": 0.0, "active": 0, "maxActive": 0})
            if file:
                step["file"] = file
            step["count"] += count
            step["active"] += 1
            step["maxActive"] = max(step["maxActive"], step["active"])
        return step, clock(), steps

    def end(step, start, _steps):
        with lock:
            step["active"] -= 1
            step["totalMs"] += (clock() - start) * 1000

    # ---------- the project's own functions ----------
    monitoring = sys.monitoring
    tool = next(i for i in (monitoring.PROFILER_ID, 3, 4) if monitoring.get_tool(i) is None)
    monitoring.use_tool_id(tool, "ctx-compile")

    def started(code, _offset):
        file = own(code.co_filename)
        if file is None or code.co_name[:1] == "<":
            return monitoring.DISABLE
        steps = current.get()
        if steps is not None:
            name = code.co_qualname.rpartition("<locals>.")[2]
            running[sys._getframe(1)] = begin(steps, name, file)

    def ended(code, _offset, _value):
        if own(code.co_filename) is None:
            return monitoring.DISABLE
        call = running.pop(sys._getframe(1), None)
        if call:
            end(*call)

    def failed(_code, _offset, _error):
        call = running.pop(sys._getframe(1), None)
        if call:
            end(*call)

    # An await suspends a function without ending it, so its waiting time counts too.
    events = monitoring.events
    monitoring.register_callback(tool, events.PY_START, started)
    monitoring.register_callback(tool, events.PY_RETURN, ended)
    monitoring.register_callback(tool, events.PY_UNWIND, failed)
    monitoring.set_events(tool, events.PY_START | events.PY_RETURN | events.PY_UNWIND)

    # ---------- requests ----------
    def write(trace, status, start, steps):
        ms = (clock() - start) * 1000
        for frame, call in list(running.items()):
            if call[2] is steps:  # a generator that was not read to its end
                running.pop(frame, None)
                end(*call)
        with lock:
            done = [{k: v for k, v in s.items() if k != "active"} for s in steps.values()]
            with open(out, "a", encoding="utf-8") as f:
                f.write(json.dumps({"id": trace, "status": status, "ms": ms, "steps": done, "calls": []}) + "\n")

    def wsgi(cls):
        original = cls.__call__

        @functools.wraps(original)
        def call(self, environ, start_response):
            trace = environ.get("HTTP_X_CTX_TRACE")
            if trace is None or current.get() is not None:
                return original(self, environ, start_response)
            status = [0]

            def respond(line, *rest):
                status[0] = int(line.split(" ", 1)[0])
                return start_response(line, *rest)

            steps = {}
            token = current.set(steps)
            start = clock()
            try:
                return original(self, environ, respond)
            finally:
                current.reset(token)
                write(trace, status[0], start, steps)

        cls.__call__ = call

    def asgi(cls):
        original = cls.__call__

        @functools.wraps(original)
        async def call(self, scope, receive, send):
            trace = dict(scope.get("headers") or ()).get(b"x-ctx-trace") if scope["type"] == "http" else None
            if trace is None or current.get() is not None:
                return await original(self, scope, receive, send)
            steps = {}
            status = [0]
            token = current.set(steps)
            start = clock()

            async def respond(message):
                if message["type"] == "http.response.start":
                    status[0] = message["status"]
                await send(message)

            try:
                await original(self, scope, receive, respond)
            finally:
                current.reset(token)
                write(trace.decode("latin-1"), status[0], start, steps)

        cls.__call__ = call

    # ---------- database queries ----------
    def label(kind, query):
        """SQL without its values, so no user data is written."""
        text = query if isinstance(query, str) else "query"
        text = re.sub(r"\b\d+(?:\.\d+)?\b", "?", re.sub(r"'(?:[^']|'')*'", "?", text))
        return f"{kind}: {' '.join(text.split())[:100]}"

    def sqlite(module):
        connect = module.connect

        class Cursor(module.Cursor):
            _ctx_label = None

            def _timed(self, count, method, *args):
                steps = current.get()
                if steps is None or self._ctx_label is None:
                    return method(*args)
                call = begin(steps, self._ctx_label, None, count)
                try:
                    return method(*args)
                finally:
                    end(*call)

            def execute(self, sql, *args):
                self._ctx_label = label("sqlite", sql)
                return self._timed(1, super().execute, sql, *args)

            def executemany(self, sql, *args):
                self._ctx_label = label("sqlite", sql)
                return self._timed(1, super().executemany, sql, *args)

            def fetchall(self):  # SQLite finds most rows while they are read
                return self._timed(0, super().fetchall)

        class Connection(module.Connection):
            def cursor(self, factory=Cursor):
                return super().cursor(factory)

            # The built-in versions of these two do not go through cursor() above.
            def execute(self, sql, *args):
                return self.cursor().execute(sql, *args)

            def executemany(self, sql, *args):
                return self.cursor().executemany(sql, *args)

        @functools.wraps(connect)
        def traced(*args, **options):
            if len(args) < 6:
                options.setdefault("factory", Connection)
            return connect(*args, **options)

        module.connect = traced

    def psycopg(module):
        def patch(cls, is_async):
            original = cls.execute

            @functools.wraps(original)
            def execute(self, query, *args, **options):
                steps = current.get()
                if steps is None:
                    return original(self, query, *args, **options)
                call = begin(steps, label("postgres", query), None)
                try:
                    return original(self, query, *args, **options)
                finally:
                    end(*call)

            @functools.wraps(original)
            async def execute_async(self, query, *args, **options):
                steps = current.get()
                if steps is None:
                    return await original(self, query, *args, **options)
                call = begin(steps, label("postgres", query), None)
                try:
                    return await original(self, query, *args, **options)
                finally:
                    end(*call)

            cls.execute = execute_async if is_async else execute

        patch(module.Cursor, False)
        patch(module.AsyncCursor, True)

    patches = {
        "flask.app": lambda m: wsgi(m.Flask),
        "starlette.applications": lambda m: asgi(m.Starlette),
        "sqlite3.dbapi2": sqlite,
        "psycopg": psycopg,
    }

    class AfterImport:
        """Patches a module right after the app imports it."""

        @staticmethod
        def find_spec(name, path=None, target=None):
            patch = patches.pop(name, None)  # popped first, so the lookup below does not come back here
            spec = importlib.util.find_spec(name) if patch else None
            if spec and spec.loader:
                load = spec.loader.exec_module

                def exec_module(module):
                    load(module)
                    try:
                        patch(module)
                    except Exception:  # tracing never breaks the app
                        pass

                spec.loader.exec_module = exec_module
            return spec

    sys.meta_path.insert(0, AfterImport)


def run_hidden_sitecustomize():
    """This file hides a sitecustomize of the user's environment, so run that one too."""
    here = os.path.normcase(os.path.dirname(os.path.abspath(__file__)))
    for folder in sys.path:
        file = os.path.join(folder, "sitecustomize.py")
        if os.path.normcase(os.path.abspath(folder)) != here and os.path.isfile(file):
            spec = importlib.util.spec_from_file_location("sitecustomize_of_the_app", file)
            spec.loader.exec_module(importlib.util.module_from_spec(spec))
            return


_out, _root = os.environ.get("CTX_TRACE_FILE"), os.environ.get("CTX_TRACE_ROOT")
if _out and _root:
    if hasattr(sys, "monitoring"):
        try:
            install(_out, _root)
        except Exception as e:  # tracing never breaks the app
            print(f"[ctx-compile] not traced: {e}", file=sys.stderr)
    else:
        with open(_out, "a", encoding="utf-8") as _f:
            _f.write(json.dumps({"id": "", "note": f"tracing needs Python 3.12 or newer, the app runs on {sys.version.split()[0]}"}) + "\n")
run_hidden_sitecustomize()
