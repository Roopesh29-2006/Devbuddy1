"""Where the app's database calls come from, which of them are the same query, and how long requests wait for a
connection. Used by sitecustomize.py for traced requests only.

Written: a file inside the app's folder, a line, a function, and a fingerprint of the query. The fingerprint has a
random key that is never saved, so nobody can turn it back into a query. Never written: SQL text or values.
"""
import functools
import hashlib
import os
import re
import sys
import threading
import time

KEY = os.urandom(16)
DEPTH = 250  # frames looked at for one call
PACKAGES = {"site-packages", "dist-packages", "node_modules", ".venv", "venv", ".tox"}
TEMPLATES = ("django.template", "jinja2")
files = {}

_COMMENT = re.compile(r"/\*.*?\*/|--[^\n]*", re.S)
_TEXT = re.compile(r"'(?:[^'\\]|\\.|'')*'")
_NUMBER = re.compile(r"(?<![\w$%:])-?\d+(?:\.\d+)?\b")
_LIST = re.compile(r"\(\s*(?:\?|%s|%\(\w+\)s|\$\d+|:\w+)(?:\s*,\s*(?:\?|%s|%\(\w+\)s|\$\d+|:\w+))*\s*\)")


_QUOTE = re.compile(r"SELECT QUOTE\(\?\)(?:, QUOTE\(\?\))*")


def debug_only(sql):
    """With DEBUG on and SQLite, Django sends this once more for every query with values, to write the query to its
    debug log. The app didn't ask for it and it doesn't happen in production, so it isn't one of the app's calls."""
    return _QUOTE.fullmatch(str(sql).strip()) is not None


@functools.lru_cache(maxsize=1000)  # in the app's memory only
def fingerprint(sql):
    """The same for two calls that differ only in their values."""
    sql = _TEXT.sub("?", str(sql))  # first: a value may look like a comment
    sql = _NUMBER.sub("?", _COMMENT.sub(" ", sql))
    sql = _LIST.sub("(?)", sql)
    return hashlib.blake2b(" ".join(sql.split()).encode("utf-8", "replace"), digest_size=8, key=KEY).hexdigest()


def app_root(start):
    """The repository the app was started in; its start folder when there is none."""
    start = os.path.abspath(start)
    at = start
    while True:
        if os.path.exists(os.path.join(at, ".git")):
            return at
        up = os.path.dirname(at)
        if up == at:
            return start
        at = up


ROOT = app_root(os.getcwd())


def own(filename):
    """The file's place in the app's folder; None for packages, Python itself and code without a file."""
    if filename in files:
        return files[filename]
    found = None
    if filename.endswith((".py", ".pyw")):
        path = os.path.abspath(filename)
        try:
            inside = os.path.relpath(path, ROOT)
        except ValueError:  # another drive
            inside = ".."
        parts = inside.replace("\\", "/").split("/")
        environment = os.path.normcase(os.path.abspath(sys.prefix)) + os.sep
        if parts[0] != ".." and not PACKAGES.intersection(parts) and not os.path.normcase(path).startswith(environment):
            found = "/".join(parts)
    if len(files) < 20000:
        files[filename] = found
    return found


def name(frame):
    """The function of a frame; a comprehension or a lambda counts as the function around it."""
    code = frame.f_code
    full = getattr(code, "co_qualname", None)
    if full is None:  # before Python 3.11
        back = frame.f_back
        if code.co_name.startswith("<") and code.co_name != "<module>" and back is not None and back.f_code.co_filename == code.co_filename:
            return name(back)
        return code.co_name
    parts = full.split(".<locals>.")  # "make_app.<locals>.page" -> "page"; "Basket.total" stays
    while len(parts) > 1 and parts[-1].startswith("<"):
        parts.pop()
    return parts[-1]


def places(frame):
    """(the nearest line of the app's own code, the own function that called it, whether a template made the call)."""
    first = caller = None
    template = False
    for _ in range(DEPTH):
        if frame is None:
            break
        file = own(frame.f_code.co_filename)
        if file is not None:
            place = (file, frame.f_lineno, name(frame))
            if first is None:
                first = place
            elif (place[0], place[2]) != (first[0], first[2]):
                caller = place
                break
        elif first is None and str(frame.f_globals.get("__name__", "")).startswith(TEMPLATES):
            template = True
        frame = frame.f_back
    return first, caller, template


def place_text(place):
    return "%s|%d|%s" % place


def mark(span):
    """Called when a span starts, in the thread and on the line that makes the call."""
    first, caller, template = places(sys._getframe(2))
    if first is None:
        return
    span.set_attribute("devbuddy.site", place_text(first))
    if caller is not None:
        span.set_attribute("devbuddy.caller", place_text(caller))
    if template:
        span.set_attribute("devbuddy.template", "yes")


def waited(nanos, size):
    """Adds to the wait of the request that runs now; 0 says: this pool's waits are measured."""
    from opentelemetry import trace
    span = trace.get_current_span()
    if span.is_recording():
        before = int((getattr(span, "attributes", None) or {}).get("devbuddy.pool.ns", 0))
        span.set_attribute("devbuddy.pool.ns", before + nanos)
        if size:
            span.set_attribute("devbuddy.pool.size", int(size))


def timed(original, waits, size):
    def call(self, *args, **kwargs):
        if not waits(args, kwargs):
            waited(0, size(self))
            return original(self, *args, **kwargs)
        begun = time.perf_counter_ns()
        try:
            return original(self, *args, **kwargs)
        finally:
            waited(time.perf_counter_ns() - begun, size(self))
    return call


def sqlalchemy_pool(module):
    """SQLAlchemy's pool blocks in its queue only when every connection is in use."""
    module.Queue.get = timed(module.Queue.get, lambda args, kwargs: args[0] if args else kwargs.get("block", True),
                             lambda queue: getattr(queue, "maxsize", 0))


def psycopg_pool(module):
    """psycopg's pool (Django's own pool option) waits in WaitingClient when no connection is free."""
    module.WaitingClient.wait = timed(module.WaitingClient.wait, lambda args, kwargs: True, lambda client: 0)
    module.ConnectionPool.getconn = noted(module.ConnectionPool.getconn)


def noted(original):
    def getconn(self, *args, **kwargs):
        waited(0, getattr(self, "max_size", 0))
        return original(self, *args, **kwargs)
    return getconn


class Sent:
    """The answer on its way out: counts its pieces and the time the server needs to send them. Changes nothing in it."""

    def __init__(self, body, begun, report, worked=None):
        self.body = body
        self.worked = worked
        self.pieces = iter(body)
        self.begun = begun
        self.report = report
        self.count = self.size = self.sending = 0
        self.left = None  # when the last piece was handed to the server

    def __iter__(self):
        return self

    def __next__(self):
        if self.left is not None:
            self.sending += time.perf_counter_ns() - self.left
            self.left = None
        piece = next(self.pieces)
        self.count += 1
        self.size += len(piece)
        self.left = time.perf_counter_ns()
        return piece

    def close(self):
        now = time.perf_counter_ns()
        if self.left is not None:
            self.sending += now - self.left
            self.left = None
        try:
            if hasattr(self.body, "close"):
                self.body.close()
        finally:
            worked, self.worked = self.worked, None
            if worked is not None:
                worked()
            report, self.report = self.report, None
            if report is not None and self.count:
                report(self.count, self.size, self.sending, now - self.begun)


def thread_cycles():
    """Windows only: a function that gives this thread's processor time in ns from the processor's own counter; None when
    it can't be used. Python's thread_time_ns looks only every 16 ms who is working there, and misses most of the short
    work between two database calls: measured 1.1 ms of 7.3 ms."""
    try:
        import ctypes
        kernel = ctypes.WinDLL("kernel32")
        ask, thread = kernel.QueryThreadCycleTime, ctypes.c_void_p(-2)  # -2: always the thread that asks
        ask.argtypes = [ctypes.c_void_p, ctypes.c_void_p]

        def cycles():
            count = ctypes.c_ulonglong()
            return count.value if ask(thread, ctypes.byref(count)) else None

        speed = 0  # cycles per ns, which never changes; the best of a few looks, as other programs can only lower it
        for _ in range(10):
            begun, first = time.perf_counter_ns(), cycles()
            while time.perf_counter_ns() - begun < 2_000_000:
                pass
            last = cycles()
            speed = max(speed, (last - first) / (time.perf_counter_ns() - begun))
        return (lambda: int(cycles() / speed)) if speed > 0 else None
    except (ImportError, OSError, AttributeError, TypeError):
        return None


_cycles = thread_cycles() if sys.platform == "win32" else None


def busy_time():
    """The processor time of this thread so far, in ns; None where Python can't tell."""
    if _cycles is not None:
        return _cycles()
    try:
        return time.thread_time_ns()
    except (AttributeError, OSError):
        return None


APP, DATABASE, OWN = range(3)


class Parts(threading.local):
    """Whose time this thread is spending: the app's, the database's or DevBuddy's. Always exactly one of them, so no moment
    counts twice. SQLite works inside the app's process, so its processor time would else look like the app's calculating."""

    def __init__(self):
        self.now = APP
        self.since = None
        self.busy = [0, 0, 0]
        self.passed = [0, 0, 0]


parts = Parts()


def turn(part):
    """From now on this thread's time belongs to {part}. Returns whose it was."""
    busy, passed = busy_time() or 0, time.perf_counter_ns()
    before = parts.now
    if parts.since is not None:
        parts.busy[before] += busy - parts.since[0]
        parts.passed[before] += passed - parts.since[1]
    parts.since = (busy, passed)
    parts.now = part
    return before


def belongs(call, part):
    """{call}, with its time counted for {part}."""
    @functools.wraps(call)
    def timed_call(*args, **kwargs):
        before = turn(part)
        try:
            return call(*args, **kwargs)
        finally:
            turn(before)
    return timed_call


def so_far():
    """(the app's processor time, the database's time, DevBuddy's time) of this thread in ns; None where Python can't tell."""
    if busy_time() is None:
        return None
    turn(parts.now)
    return parts.busy[APP], parts.passed[DATABASE], parts.passed[OWN]


def driver_calls(module):
    """OpenTelemetry's wrapper around a driver's calls: the call itself is the database, all around it is DevBuddy."""
    original = module.CursorTracer.traced_execution

    def traced_execution(self, cursor, query_method, *args, **kwargs):
        return original(self, cursor, belongs(query_method, DATABASE), *args, **kwargs)

    module.CursorTracer.traced_execution = belongs(traced_execution, OWN)

    def fetch(name):
        def fetched(self, *args, **kwargs):
            before = turn(OWN)
            try:
                call = getattr(self.__wrapped__, name)
                # SQLite finds the rows only while they are read; other databases have already sent them
                turn(DATABASE if in_process(self) else before)
                return call(*args, **kwargs)
            finally:
                turn(before)
        return fetched

    def in_process(cursor):
        return cursor._self_cursor_tracer._db_api_integration.database_system == "sqlite"

    for name in ("fetchone", "fetchmany", "fetchall"):
        setattr(module.TracedCursorProxy, name, fetch(name))
    module.TracedCursorProxy.__iter__ = lambda self: iter(self.fetchone, None) if in_process(self) else iter(self.__wrapped__)


def engine_calls(module):
    """What OpenTelemetry does before and after each of SQLAlchemy's calls is DevBuddy's time."""
    module.EngineTracer._before_cur_exec = belongs(module.EngineTracer._before_cur_exec, OWN)
    module._after_cur_exec = belongs(module._after_cur_exec, OWN)


def working(report, before):
    """A function that says, once, what this thread did since {before}; None when nobody wants to know."""
    tell, thread = getattr(report, "worked", None), threading.get_ident()
    if tell is None or before is None:
        return None

    def worked():
        if threading.get_ident() == thread:  # another thread's time says nothing about this request
            tell(*(max(0, now - then) for now, then in zip(so_far(), before)))
    return worked


def counted(call, traced):
    """A WSGI app's __call__, with the answers of traced requests counted. {traced}: () -> a function that takes the
    counts, or None; called with True before the request and with False after it, in the request's thread. When that
    function has a {worked}, it gets what this thread did for the request: see so_far."""
    @functools.wraps(call)
    def answer(self, environ, start_response):
        begun, before = time.perf_counter_ns(), so_far()
        traced(True)
        body = call(self, environ, start_response)
        report = traced(False)
        worked = working(report, before)
        files = environ.get("wsgi.file_wrapper") if isinstance(environ, dict) else None
        if report is None or hasattr(body, "__len__") or isinstance(files, type) and isinstance(body, files):
            if worked is not None:
                worked()
            return body  # one piece, or a file that the server sends in its own way
        return Sent(body, begun, report, worked)
    return answer
