"""DevBuddy's tracing for one start of a Flask or Django app. Python loads this file by itself through PYTHONPATH.

It records requests and database calls with OpenTelemetry and appends them to DevBuddy's own trace file, the
same file and format the Java agent writes. Only the fields DevBuddy's rules read are written: never
SQL text, values, headers or addresses. The app's files, packages and settings files are not changed.
If anything here fails, the app starts without tracing.
"""
import os
import sys

SERVICE = "angio-target"  # the name the Java agent uses
HERE = os.path.dirname(os.path.abspath(__file__))


def note(text):
    """One line for DevBuddy: what is traced, or why not."""
    try:
        with open(STATUS, "a", encoding="utf-8") as f:
            f.write(text + "\n")
    except OSError:
        pass


def install(trace_file, sample, lib, round_file, calls):
    import importlib.util
    import json
    import threading
    import time
    from urllib.parse import urlsplit

    if importlib.util.find_spec("opentelemetry") is not None:
        note("own")  # the app traces itself; a second copy would mix with it
        return
    sys.path.append(lib)  # after the app's own packages, so the app's versions win

    from opentelemetry.sdk.resources import Resource
    from opentelemetry.sdk.trace import TracerProvider
    from opentelemetry.sdk.trace.export import BatchSpanProcessor, SpanExporter, SpanExportResult, SpanProcessor
    from opentelemetry.sdk.trace.sampling import Decision, ParentBased, Sampler, SamplingResult, TraceIdRatioBased
    from wrapt import register_post_import_hook

    drivers = set()  # database systems whose driver is traced: SQLAlchemy's span of the same call is left out
    lock = threading.Lock()

    def attribute(key, value):
        return {"key": key, "value": {"stringValue": str(value)}}

    def path_of(a):
        """The path without host and query. Some servers give only the whole address."""
        path = a.get("url.path") or a.get("http.target")
        return str(path).split("?")[0] if path else urlsplit(str(a.get("http.url") or "")).path

    def convert(span):
        a = span.attributes or {}
        kind = span.kind.value + 1  # OTLP numbers
        out = []
        method = a.get("http.request.method") or a.get("http.method")
        if method:
            out.append(attribute("http.request.method", method))
            route = a.get("http.route")
            if route is not None:
                out.append(attribute("http.route", "/" + readable(str(route)).lstrip("/")))
            elif kind == 2:
                out.append(attribute("url.path", path_of(a)))
        system = a.get("db.system.name") or a.get("db.system")
        if system:
            if a.get("db.query.text") or a.get("db.statement"):  # looked at, never written
                if calls.debug_only(a.get("db.query.text") or a.get("db.statement")):
                    return None
                if "sqlalchemy" in span.instrumentation_scope.name and system in drivers:
                    return None
                out.append(attribute("db.system.name", system))
                out.append(attribute("devbuddy.query", calls.fingerprint(a.get("db.query.text") or a.get("db.statement"))))
                for key in ("devbuddy.site", "devbuddy.caller", "devbuddy.template"):
                    if key in a:
                        out.append(attribute(key, a[key]))
            else:
                kind = 1  # opening a connection is not a database call
        if "devbuddy.pool.ns" in a:
            out.append(attribute("devbuddy.pool.ns", a["devbuddy.pool.ns"]))
            if "devbuddy.pool.size" in a:
                out.append(attribute("devbuddy.pool.size", a["devbuddy.pool.size"]))
        parent = span.parent
        return {
            "traceId": format(span.context.trace_id, "032x"),
            "spanId": format(span.context.span_id, "016x"),
            "parentSpanId": format(parent.span_id, "016x") if parent else "",
            "kind": kind,
            "startTimeUnixNano": str(span.start_time),
            "endTimeUnixNano": str(span.end_time),
            "attributes": out,
        }

    class FileExporter(SpanExporter):
        def export(self, spans):
            kept = [s for s in map(convert, spans) if s is not None]
            if not kept:
                return SpanExportResult.SUCCESS
            line = json.dumps({"resourceSpans": [{"resource": {"attributes": [attribute("service.name", SERVICE)]}, "scopeSpans": [{"spans": kept}]}]}, separators=(",", ":")) + "\n"
            try:
                with lock, open(trace_file, "ab", buffering=0) as f:
                    f.write(line.encode("ascii"))
            except OSError:
                return SpanExportResult.FAILURE
            return SpanExportResult.SUCCESS

    class FirstThenShare(Sampler):
        """Traces the first 20 requests of every page after DevBuddy says a check begins, then the normal share."""

        def __init__(self, share):
            self.share = share
            self.seen = None  # until the first check begins: the normal share only
            self.round = 0
            self.looked = 0.0
            self.lock = threading.Lock()

        def should_sample(self, parent_context, trace_id, name, kind=None, attributes=None, links=None, trace_state=None):
            a = attributes or {}
            path = path_of(a)
            if path and kind is not None and kind.value == 1:
                method = a.get("http.request.method") or a.get("http.method")
                if self.is_first((method, path)):
                    return SamplingResult(Decision.RECORD_AND_SAMPLE, attributes)
            return self.share.should_sample(parent_context, trace_id, name, kind, attributes, links)

        def is_first(self, page):
            with self.lock:
                now = time.monotonic()
                if now - self.looked >= 0.1:
                    self.looked = now
                    try:
                        begun = os.stat(round_file).st_mtime_ns
                    except OSError:
                        begun = 0
                    if begun and begun != self.round:
                        self.round = begun
                        self.seen = {}
                if self.seen is None:
                    return False
                n = self.seen.get(page, 0)
                if n >= 20 or (n == 0 and len(self.seen) >= 1000):
                    return False
                self.seen[page] = n + 1
                return True

        def get_description(self):
            return "FirstThenShare"

    provider = TracerProvider(resource=Resource({"service.name": SERVICE}),
                              sampler=ParentBased(FirstThenShare(TraceIdRatioBased(sample))))

    now = threading.local()  # the request that this thread's server is answering

    def sent(before):
        if before:
            now.span = None
            return None
        span, now.span = getattr(now, "span", None), None
        if span is None:
            return None

        def write(*pairs):
            begun = time.time_ns()
            line = json.dumps({"resourceSpans": [{"resource": {"attributes": [attribute("service.name", SERVICE)]}, "scopeSpans": [{"spans": [{
                "traceId": format(span.context.trace_id, "032x"), "spanId": os.urandom(8).hex(),
                "parentSpanId": format(span.context.span_id, "016x"), "kind": 1,
                "startTimeUnixNano": str(begun), "endTimeUnixNano": str(begun),
                "attributes": [attribute("devbuddy." + k, v) for k, v in pairs]}]}]}]}, separators=(",", ":")) + "\n"
            try:
                with lock, open(trace_file, "ab", buffering=0) as f:
                    f.write(line.encode("ascii"))
            except OSError:
                pass

        def report(pieces, size, sending, total):
            write(("sent.pieces", pieces), ("sent.bytes", size), ("sent.ns", sending), ("sent.total.ns", total))
        report.worked = lambda cpu, database, own: write(("cpu.ns", cpu), ("db.ns", database), ("own.ns", own), ("process", os.getpid()))
        return report

    def count_pieces(module, cls):
        def on(m):
            try:
                app = getattr(m, cls)
                app.__call__ = calls.counted(app.__call__, sent)
            except Exception as e:
                note("failed pieces " + type(e).__name__)
        register_post_import_hook(on, module)

    count_pieces("flask.app", "Flask")
    count_pieces("django.core.handlers.wsgi", "WSGIHandler")

    class Places(SpanProcessor):
        def on_start(self, span, parent_context=None):
            if span.kind.value == 1:
                now.span = span
            scope = span.instrumentation_scope.name if span.instrumentation_scope else ""
            if span.kind.value == 2 and not scope.endswith(".requests"):
                try:
                    calls.mark(span)
                except Exception:
                    pass  # the call is counted without its place

    provider.add_span_processor(Places())
    provider.add_span_processor(BatchSpanProcessor(FileExporter(), max_queue_size=200000,
                                                   schedule_delay_millis=500, max_export_batch_size=4096))

    def turn_on(name, module, cls, system=None):
        try:
            tracer = getattr(__import__(module, fromlist=[cls]), cls)()
            tracer.instrument(tracer_provider=provider)
            if not tracer.is_instrumented_by_opentelemetry:
                note("unsupported " + name)
                return
            if system:
                drivers.add(system)
            note("on " + name)
        except Exception as e:
            if name == "sqlalchemy" and isinstance(e, ImportError):
                note("on sqlalchemy")  # all but its async part, which needs a package the app does not have
            else:
                note("failed " + name + " " + type(e).__name__)

    def when_imported(name, cls, system=None):
        base = "opentelemetry.instrumentation." + name
        register_post_import_hook(lambda _m: turn_on(name, base, cls, system), name)

    when_imported("flask", "FlaskInstrumentor")
    when_imported("psycopg2", "Psycopg2Instrumentor", "postgresql")
    when_imported("psycopg", "PsycopgInstrumentor", "postgresql")
    when_imported("pymysql", "PyMySQLInstrumentor", "mysql")
    when_imported("sqlite3", "SQLite3Instrumentor", "sqlite")
    when_imported("sqlalchemy", "SQLAlchemyInstrumentor")
    when_imported("requests", "RequestsInstrumentor")

    def pool(name, module, hook, what="pool "):
        def on(m):
            try:
                hook(m)
            except Exception as e:
                note("failed " + what + name + " " + type(e).__name__)
        register_post_import_hook(on, module)

    pool("driver", "opentelemetry.instrumentation.dbapi", calls.driver_calls, "parts ")
    pool("engine", "opentelemetry.instrumentation.sqlalchemy.engine", calls.engine_calls, "parts ")

    pool("sqlalchemy", "sqlalchemy.util.queue", calls.sqlalchemy_pool)
    pool("psycopg", "psycopg_pool.pool", calls.psycopg_pool)

    def django(handlers):  # its settings are ready only when the handler loads the middleware
        original = handlers.BaseHandler.load_middleware

        def load_middleware(self, *args, **kwargs):
            handlers.BaseHandler.load_middleware = original
            turn_on("django", "opentelemetry.instrumentation.django", "DjangoInstrumentor")
            return original(self, *args, **kwargs)

        handlers.BaseHandler.load_middleware = load_middleware

    register_post_import_hook(django, "django.core.handlers.base")
    note("ready")


def _load(name):
    """A file next to this one, without putting its folder on the app's path."""
    import importlib.util
    spec = importlib.util.spec_from_file_location(name, os.path.join(HERE, name + ".py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def start():
    trace_file = os.environ.pop("DEVBUDDY_TRACE_FILE", None)
    sample = os.environ.pop("DEVBUDDY_TRACE_SAMPLE", "")
    lib = os.environ.pop("DEVBUDDY_TRACE_LIB", None)
    round_file = os.environ.pop("DEVBUDDY_TRACE_ROUND", "")
    # programs the app starts are not traced
    rest = [p for p in os.environ.get("PYTHONPATH", "").split(os.pathsep) if p and os.path.abspath(p) != HERE]
    if rest:
        os.environ["PYTHONPATH"] = os.pathsep.join(rest)
    else:
        os.environ.pop("PYTHONPATH", None)
    if trace_file and lib:
        try:
            install(trace_file, float(sample), lib, round_file, _load("devbuddy_calls"))
        except Exception as e:
            note("failed setup " + type(e).__name__)


STATUS = os.environ.pop("DEVBUDDY_TRACE_STATUS", os.devnull)
sys.path[:] = [p for p in sys.path if os.path.abspath(p or ".") != HERE]
try:
    readable = _load("devbuddy_pages").readable  # the page list and the traces name a page the same way
    start()
except Exception as _e:
    note("failed setup " + type(_e).__name__)

# the environment's own sitecustomize, which this file stood in front of
_me = sys.modules.pop("sitecustomize", None)
try:
    import sitecustomize  # noqa: F401
except ImportError:
    if _me is not None:
        sys.modules["sitecustomize"] = _me  # Python looks it up once more after this file
