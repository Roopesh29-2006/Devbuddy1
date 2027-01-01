"""Keeps a copy of a Flask or Django app away from real data. Used only for the copy of a consistency check.

Python loads this file by itself, as "sitecustomize", through PYTHONPATH, before any code of the app. The app may then open
SQLite databases inside its copy only, write files inside its copy and the temporary folder only, and may not connect to
any other program or computer: a database server, a cache, a mail server or a payment service would be the real one.
The only exception is the private PostgreSQL server that DevBuddy may have made for this copy.
What was refused is told to DevBuddy in a file (paths, names and ports; never a value, a host name or SQL).

It guards against accidents, not against an app that wants to get around it.
"""
import functools
import os
import re
import sys
import time
import _thread
from urllib.parse import unquote

HERE = os.path.dirname(os.path.abspath(__file__))
OLDEST = (3, 11)  # Connection.setlimit, which turns ATTACH off: SQLite would open a file that nothing here sees
WRITES = os.O_WRONLY | os.O_RDWR | os.O_CREAT | os.O_TRUNC | os.O_APPEND
# They reach a database or another computer in their own compiled code, where nothing here sees it.
DRIVERS = frozenset("""psycopg psycopg_c psycopg_binary psycopg2 psycopg2cffi MySQLdb _mysql mariadb oracledb cx_Oracle pyodbc
pymssql _mssql ibm_db duckdb lmdb plyvel leveldb apsw pysqlite3 sqlcipher3 pysqlcipher3 pycurl grpc zmq confluent_kafka uvloop""".split())
POSTGRES = frozenset(["psycopg", "psycopg_c", "psycopg_binary", "psycopg2"])
PATHS = {"os.remove": 1, "os.rmdir": 1, "os.truncate": 1, "os.rename": 2, "os.link": 2, "os.symlink": 2, "shutil.rmtree": 1, "shutil.move": 2,
         "os.chmod": 1, "os.utime": 1}
PROGRAMS = frozenset(["os.system", "os.exec", "os.posix_spawn", "os.spawn", "os.startfile", "os.startfile/2"])

_busy = _thread._local()
_said = set()
_file = None


class Refused(PermissionError):
    pass


def real(path):
    return os.path.normcase(os.path.realpath(os.fsdecode(path)))


def inside(path, folder):
    return path == folder or path.startswith(folder.rstrip(os.sep) + os.sep)


def say(*words):
    before, _busy.now = getattr(_busy, "now", False), True
    try:
        tell(*words)
    finally:
        _busy.now = before


def tell(*words):
    global _file
    line = "\t".join(str(w).replace("\t", " ").replace("\n", " ") for w in words)
    key = (os.getpid(), line)
    if key in _said:
        return
    if _file is None or _file[0] != os.getpid():  # a forked worker writes its own
        _file = (os.getpid(), os.open(os.path.join(SAYS, "%d.txt" % os.getpid()), os.O_WRONLY | os.O_CREAT | os.O_APPEND | getattr(os, "O_BINARY", 0)))
    os.write(_file[1], (line + "\n").encode("utf-8", "surrogatepass"))
    _said.add(key)


def refuse(kind, what, words):
    say("blocked", kind, what)
    raise Refused("DevBuddy's safe copy: " + words)


def reads(action, table, *_):
    """Only looks: which table a statement reads, once in 50 ms. Everything is allowed."""
    if action == 20 and table and not table.startswith("sqlite_"):  # SQLITE_READ
        say("read", int(time.monotonic() * 20), table)
    return 0


def without_attach():
    """ATTACH opens a file that no event tells of, so every connection is made with none allowed."""
    try:
        import _sqlite3
        import sqlite3
        import sqlite3.dbapi2
    except ImportError:
        return
    make = _sqlite3.connect

    @functools.wraps(make)
    def connect(*args, **more):
        if READS:  # a statement that is kept would be read again without a word
            if len(args) > 6:
                args = args[:6] + (0,) + args[7:]
            else:
                more["cached_statements"] = 0
        _busy.connects = True
        try:
            made = make(*args, **more)
        finally:
            _busy.connects = False
        made.setlimit(sqlite3.SQLITE_LIMIT_ATTACHED, 0)
        if READS:
            made.set_authorizer(reads)
        return made

    for module in (_sqlite3, sqlite3, sqlite3.dbapi2):
        module.connect = connect


def database(name):
    if not getattr(_busy, "connects", False):
        refuse("database", "unknown", "a database can only be opened with sqlite3.connect")
    try:
        name = os.fsdecode(name)
    except TypeError:
        refuse("database", "unknown", "this database can't be checked")
    if name.startswith("file:"):
        path, _, options = name[5:].partition("#")[0].partition("?")
        if "mode=memory" in options.split("&"):
            name = ":memory:"
        else:
            if path.startswith("//"):
                path = "/" + path[2:].partition("/")[2]
            name = unquote(path)
            if os.name == "nt" and len(name) > 2 and name[0] == "/" and name[2] == ":":
                name = name[1:]
    if name in ("", ":memory:"):
        say("memory")
        return
    path = real(name)
    if not inside(path, COPY):
        refuse("database", os.path.realpath(name), "the app tried to open a database outside its copy")
    say("database", os.path.realpath(name))


def writes(path):
    if isinstance(path, int) or path is None:
        return
    name = os.fsdecode(path)
    if name.lower() in (os.devnull.lower(), "\\\\.\\nul", "/dev/tty", "/dev/null"):
        return
    at = real(name)
    if inside(at, COPY):
        return
    if any(inside(at, own) for own in HOME) or not any(inside(at, w) for w in WRITABLE):
        refuse("file", os.path.realpath(name), "the app tried to change a file outside its copy")


def program(executable, words, env):
    """Only Python itself, with this file in front of it, may be started."""
    if isinstance(words, (list, tuple)):
        words = [os.fsdecode(w) for w in words]
    else:
        words = [a or b for a, b in re.findall(r'"([^"]*)"|(\S+)', os.fsdecode(words or ""))]
    first = os.fsdecode(executable) if executable else words[0] if words else ""
    name = os.path.basename(first.replace("\\", "/")).lower()
    flags = []
    for w in words[1:]:
        if not w.startswith("-") or w == "-":
            break
        if not w.startswith("--"):
            flags.append(w)
            if w[1:2] in ("c", "m"):
                break
    env = os.environ if env is None else env
    try:
        guarded = env.get("DEVBUDDY_ISOLATION") and HERE in (env.get("PYTHONPATH") or "").split(os.pathsep)
    except (AttributeError, TypeError):
        guarded = False
    skips = any(set(f[1:].split("c")[0].split("m")[0]) & set("EIS") for f in flags)
    if not name.startswith("python") or not guarded or skips:
        refuse("program", name or "unknown", "the app tried to start another program")


def connects(address):
    # Windows has no socketpair of its own: Python connects two sockets of this same program (asyncio needs that)
    f = sys._getframe()
    while f and f.f_code.co_filename == __file__:
        f = f.f_back
    if f and f.f_code.co_name in ("socketpair", "_fallback_socketpair") and os.path.basename(f.f_code.co_filename) == "socket.py":
        return
    where = "another computer"
    if isinstance(address, tuple) and len(address) > 1:
        if str(address[0]).startswith("127.") or address[0] in ("localhost", "::1"):
            where = "this computer"
        where += ", port %s" % address[1]
    else:
        where = "a local socket"
    refuse("network", where, "the app tried to connect to another program or computer")


def private(parts):
    """The connection settings as one string, only when they mean the copy's own PostgreSQL server."""
    parts = {k: str(v) for k, v in parts.items() if v is not None}
    for key, name in (("host", "PGHOST"), ("port", "PGPORT")):
        if not parts.get(key):
            parts[key] = os.environ.get(name, "")
    if parts["host"] != "127.0.0.1" or parts["port"] != PRIVATE or parts.get("hostaddr", "127.0.0.1") != "127.0.0.1" or "service" in parts:
        refuse("server", "port " + (parts["port"] if parts["port"].isdigit() else "unknown"), "the app tried to use another database server")
    parts["hostaddr"] = "127.0.0.1"  # written out, so that no variable or file of this computer can name another
    say("postgres")
    return " ".join("%s='%s'" % (k, v.replace("\\", "\\\\").replace("'", "\\'")) for k, v in parts.items())


def psycopg2_checked(module):
    make, parse = module._connect, module.parse_dsn

    class connection(module.connection):
        def __init__(self, dsn, *args, **more):
            super().__init__(private(parse(dsn)), *args, **more)

    def _connect(dsn, connection_factory=None, **more):
        return make(private(parse(dsn)), connection_factory=connection_factory or connection, **more)

    module.connection, module._connect = connection, _connect


def psycopg_checked(module):
    def checked(make):
        @functools.wraps(make)
        def connect(conninfo, *args, **more):
            from psycopg.conninfo import conninfo_to_dict
            return make(private(conninfo_to_dict(conninfo)), *args, **more)
        return connect

    known = [n for n in ("connect", "connect_start") if hasattr(module, n)]  # the second one since 3.3
    if not known:
        say("blocked", "driver", "psycopg")
        raise ImportError("DevBuddy's safe copy: this version of psycopg can't be checked")
    for name in known:
        setattr(module, name, checked(getattr(module, name)))


CHECKED = {"psycopg2._psycopg": psycopg2_checked, "psycopg.generators": psycopg_checked}


class Checks:
    """Puts the check into a PostgreSQL driver as it is loaded: it connects in compiled code, which no event tells of."""

    @staticmethod
    def find_spec(name, path=None, target=None):
        if name not in CHECKED:
            return None
        for finder in sys.meta_path:
            spec = None if finder is Checks else finder.find_spec(name, path, target)
            if spec is not None:
                load = spec.loader.exec_module

                def exec_module(module):
                    load(module)
                    CHECKED[name](module)

                spec.loader.exec_module = exec_module
                return spec
        return None


def listens(address):
    if isinstance(address, tuple) and len(address) > 1 and not (str(address[0]).startswith("127.") or address[0] in ("localhost", "::1")):
        refuse("listen", "port %s" % address[1], "the app tried to listen to other computers")


def look(event, args):
    if event == "open":
        if isinstance(args[2], int) and args[2] & WRITES:
            writes(args[0])
    elif event == "import":
        if args[0].partition(".")[0] in DRIVERS and not (PRIVATE and args[0].partition(".")[0] in POSTGRES):
            say("blocked", "driver", args[0].partition(".")[0])
            raise ImportError("DevBuddy's safe copy: %s is not available, because it could reach real data" % args[0], name=args[0])
    elif event == "sqlite3.connect":
        database(args[0])
    elif event in ("socket.connect", "socket.sendto", "socket.sendmsg"):
        if event != "socket.sendmsg" or args[1] is not None:
            connects(args[1])
    elif event == "socket.bind":
        listens(args[1])
    elif event == "os.mkdir":
        if not os.path.isdir(args[0]):
            writes(args[0])
    elif event in PATHS:
        for path in args[:PATHS[event]]:
            writes(path)
    elif event == "subprocess.Popen":
        program(args[0], args[1], args[3])
        _busy.checked = os.name == "nt"
    elif event == "_winapi.CreateProcess":  # after subprocess.Popen, or alone from multiprocessing; its command can't be read (a fault of Python)
        if not getattr(_busy, "checked", False):
            program(args[0] or "unknown", (), None)
        _busy.checked = False
    elif event in PROGRAMS:
        refuse("program", "a system command", "the app tried to start another program")


WATCHED = frozenset(["open", "import", "sqlite3.connect", "socket.connect", "socket.sendto", "socket.sendmsg", "socket.bind",
                     "os.mkdir", "subprocess.Popen", "_winapi.CreateProcess", *PATHS, *PROGRAMS])


def hook(event, args):
    if event not in WATCHED or getattr(_busy, "now", False):
        return
    _busy.now = True
    try:
        look(event, args)
    finally:
        _busy.now = False


SAYS = os.environ.get("DEVBUDDY_ISOLATION")
READS = os.environ.get("DEVBUDDY_ISOLATION_READS")
PRIVATE = os.environ.get("DEVBUDDY_ISOLATION_POSTGRES")  # the port of the copy's own server
if SAYS:
    COPY = real(os.environ["DEVBUDDY_ISOLATION_COPY"])
    HOME = [real(p) for p in os.environ["DEVBUDDY_ISOLATION_HOME"].split(os.pathsep) if p]
    WRITABLE = [real(p) for p in os.environ["DEVBUDDY_ISOLATION_WRITES"].split(os.pathsep) if p]
    if sys.version_info < OLDEST:
        say("old", "%d.%d" % sys.version_info[:2])
        os._exit(97)  # before any code of the app
    without_attach()
    if PRIVATE:
        sys.meta_path.insert(0, Checks)
    sys.addaudithook(hook)
    say("on")
    if hasattr(os, "register_at_fork"):
        os.register_at_fork(after_in_child=lambda: say("on"))

# the next sitecustomize, which this file stood in front of
sys.path[:] = [p for p in sys.path if os.path.abspath(p or ".") != HERE]
_me = sys.modules.pop("sitecustomize", None)
try:
    import sitecustomize  # noqa: F401
except ImportError:
    if _me is not None:
        sys.modules["sitecustomize"] = _me
