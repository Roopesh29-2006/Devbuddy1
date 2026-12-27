"""Prints the pages of a Django project as JSON. Run in the folder of manage.py; its argument is the project's root.

The URL patterns are built by code (include, apps, i18n), so Django itself is asked for them.
"""
import inspect
import json
import os
import re
import sys

MAX_CODE = 6000


def names_in(func, depth=0, seen=None):
    """Names and texts used by a function and by the functions it holds on to."""
    seen = set() if seen is None else seen
    if depth > 4 or id(func) in seen:
        return set()
    seen.add(id(func))
    out = set()
    if inspect.isfunction(func):
        out |= set(func.__code__.co_names)
        for cell in func.__closure__ or ():
            try:
                out |= names_in(cell.cell_contents, depth + 1, seen)
            except ValueError:
                pass
    elif isinstance(func, str):
        out.add(func)
    elif isinstance(func, (list, tuple, set)):
        for f in func:
            out |= names_in(f, depth + 1, seen)
    return out


def tests_on(view):
    """What `login_required`, `permission_required` and decorators like them ask of the user."""
    guards = []
    seen = set()
    while view is not None and id(view) not in seen:
        seen.add(id(view))
        for name, cell in zip(getattr(getattr(view, "__code__", None), "co_freevars", ()), getattr(view, "__closure__", None) or ()):
            if name == "test_func":
                asked = names_in(cell.cell_contents)
                if asked & {"is_staff", "is_superuser"}:
                    guards.append("staff_required")
                elif asked & {"has_perms", "has_perm"} or any(re.fullmatch(r"\w+\.\w+", a) for a in asked):
                    guards.append("permission_required")
                elif "is_authenticated" in asked:
                    guards.append("login_required")
        if "admin_view" in getattr(view, "__qualname__", ""):
            guards.append("staff_required")
        view = getattr(view, "__wrapped__", None)
    return guards


def plain(pattern):
    """`^orders/(?P<pk>\\d+)/$` and `orders/<int:pk>/` -> `orders/:pk/`; None when it has other rules in it."""
    p = re.sub(r"<(?:\w+:)?(\w+)>", r":\1", pattern) if "(?P<" not in pattern else pattern
    while True:
        at = p.find("(?P<")
        if at < 0:
            break
        depth, end = 0, at
        for end in range(at, len(p)):
            depth += {"(": 1, ")": -1}.get(p[end], 0)
            if depth == 0:
                break
        p = p[:at] + ":" + p[at + 4 : p.index(">", at)] + p[end + 1 :]
    p = re.sub(r"^\^|\$$|\\Z$", "", p).replace("\\.", ".").replace("\\-", "-").replace("\\/", "/")
    return None if re.search(r"[\\()\[\]*+?|^$]", p) else p


def main(root):
    sys.path.insert(0, os.getcwd())
    manage = open("manage.py", encoding="utf-8").read()
    found = re.search(r"DJANGO_SETTINGS_MODULE['\"]\s*,\s*['\"]([\w.]+)", manage)
    if found:
        os.environ.setdefault("DJANGO_SETTINGS_MODULE", found.group(1))
    import django

    django.setup()
    from django.urls import get_resolver

    root = os.path.normcase(os.path.realpath(root)) + os.sep
    pages, outside, odd = [], 0, []

    def walk(patterns, prefix):
        nonlocal outside
        for p in patterns:
            here = prefix + [str(p.pattern)]
            if hasattr(p, "url_patterns"):
                walk(p.url_patterns, here)
                continue
            view = p.callback
            cls = getattr(view, "view_class", None) or getattr(view, "cls", None)
            inner = inspect.unwrap(view)
            target = cls or inner
            try:
                file = os.path.realpath(inspect.getsourcefile(target))
                lines, line = inspect.getsourcelines(target)
            except (TypeError, OSError):
                outside += 1
                continue
            if not os.path.normcase(file).startswith(root) or "site-packages" in file:
                outside += 1
                continue
            parts = [plain(h) for h in here]
            if None in parts:
                odd.append("".join(here))
                continue
            code = "".join(lines)
            guards = tests_on(view)
            if cls:
                bases = {c.__name__ for c in cls.__mro__}
                guards += sorted(b for b in bases if b in ("LoginRequiredMixin", "PermissionRequiredMixin", "UserPassesTestMixin", "StaffRequiredMixin"))
                guards += [c.__name__ for c in getattr(cls, "permission_classes", ()) if inspect.isclass(c) and c.__name__ != "AllowAny"]
                methods = [m.upper() for m in ("get", "post", "put", "patch", "delete") if m in cls.http_method_names and hasattr(cls, m)]
                # ProcessFormView sends PUT to the same place as POST.
                if "POST" in methods and "ProcessFormView" in bases:
                    methods = [m for m in methods if m != "PUT"]
            else:
                methods = ["GET"] + (["POST"] if re.search(r"\bPOST\b", code) else [])
            pages.append(
                {
                    "path": "/" + "".join(parts),
                    "methods": methods,
                    "file": file[len(root) :].replace("\\", "/"),
                    "line": line + (1 if line == 0 else 0),
                    "name": target.__qualname__,
                    "guards": guards,
                    "code": code[:MAX_CODE],
                }
            )

    walk(get_resolver().url_patterns, [])
    print("SAFEBUDDY" + json.dumps({"pages": pages, "outside": outside, "odd": odd}))


main(sys.argv[1])
