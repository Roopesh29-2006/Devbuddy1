"""Tells DevBuddy which files the code of a running app came from, when it asks. Used only for the copies of "Test a fix".

Python loads this file by itself, as "sitecustomize", through PYTHONPATH. DevBuddy asks by writing a file into its own
folder; the answer is a file beside it with one line for each loaded module: its name and its file. Nothing of the app is
read, imported or changed, and after the last question (before the load test) nothing of this runs any more.
"""
import os
import sys
import threading
from time import sleep

HERE = os.path.dirname(os.path.abspath(__file__))
EVERY_S = 0.1


def loaded():
    for _ in range(20):
        try:
            modules = list(sys.modules.items())
            break
        except RuntimeError:  # another thread is importing
            sleep(EVERY_S)
    else:
        modules = []
    kind = type(sys)
    for name, module in modules:
        if not isinstance(module, kind):
            continue
        try:
            inside = object.__getattribute__(module, "__dict__")  # never wakes a module that loads itself later
            file = inside.get("__file__")
            if name == "__main__" and getattr(inside.get("__spec__"), "name", None):
                name = "__main__ " + inside["__spec__"].name
        except Exception:
            continue
        if isinstance(file, str) and "\n" not in file and "\t" not in name:
            yield name + "\t" + os.path.abspath(file)


def answer(folder, question):
    lines = ["library\t" + os.path.dirname(os.path.abspath(os.__file__)), *loaded(), "end\t"]
    to = os.path.join(folder, "%s.%d.txt" % (question, os.getpid()))
    with open(to + ".part", "w", encoding="utf-8", errors="surrogatepass") as f:
        f.write("\n".join(lines))
    os.replace(to + ".part", to)


def listen(folder):
    for question in ("started", "opened"):
        while not os.path.exists(os.path.join(folder, question)):
            if not os.path.isdir(folder):
                return
            sleep(EVERY_S)
        try:
            answer(folder, question)
        except OSError:
            return


def begin(folder):
    threading.Thread(target=listen, args=(folder,), name="devbuddy-code", daemon=True).start()


_folder = os.environ.get("DEVBUDDY_CODE_CHECK")
sys.path[:] = [p for p in sys.path if os.path.abspath(p or ".") != HERE]
if _folder and os.path.isdir(_folder):
    try:
        begin(_folder)
        if hasattr(os, "register_at_fork"):  # gunicorn's workers: a thread doesn't live on in them
            os.register_at_fork(after_in_child=lambda: begin(_folder))
    except Exception:
        pass  # no answer: DevBuddy then says that it couldn't check

# the environment's own sitecustomize, which this file stood in front of
_me = sys.modules.pop("sitecustomize", None)
try:
    import sitecustomize  # noqa: F401
except ImportError:
    if _me is not None:
        sys.modules["sitecustomize"] = _me  # Python looks it up once more after this file
