"""Runs DevBuddy on the practice shops and scores its answers (see README.md). Windows, Python 3.11+, no packages needed.

    python benchmark/run.py [--rounds 3] [--database postgres|sqlite] [--only go,flask-healthy] [--port 19190]
"""
import argparse
import ctypes
import datetime
import json
import os
import pathlib
import re
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request

import score

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parent
JAR = ROOT / "agent" / "target" / "devbuddy-agent.jar"
SHOPS = pathlib.Path(os.environ["LOCALAPPDATA"]) / "DevBuddy" / "benchmark"
SHOP_PORT = {"flask": 5000, "django": 8000, "go": 8080}
SECONDS = 5  # per level of a check
FIX_SECONDS = 4
PS = ["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File"]


def git(repo, *args):
    return subprocess.run(["git", "-C", str(repo), "-c", "user.name=DevBuddy benchmark", "-c", "user.email=benchmark@localhost",
                           "-c", "commit.gpgsign=false", *args], check=True, capture_output=True, text=True).stdout


def make_shop(shop):
    """The shop's own repository with one branch per case; an existing one is used as it is."""
    repo = SHOPS / shop
    if not repo.exists():
        subprocess.run([*PS, str(ROOT / "tools/shops/make-practice.ps1"), "-Shop", shop, "-Out", str(repo)], check=True)
    have = git(repo, "branch", "--format=%(refname:short)").split()
    for name in ("none", "breaks-test", "no-faster", "calculation"):
        patch = HERE / "patches" / f"{shop}-{name}.patch"
        branch = ("case/" if name == "calculation" else "fix/") + name
        if patch.exists() and branch not in have:
            git(repo, "switch", "-q", "-c", branch, "main")
            git(repo, "apply", "--index", str(patch))
            git(repo, "commit", "-q", "-m", "Change the shop")
    git(repo, "switch", "-q", "main")
    drop_copies(repo)
    return repo


def drop_copies(repo):
    """Removes the copies an interrupted proof of this benchmark's own repository left in DevBuddy's folder."""
    for line in git(repo, "worktree", "list", "--porcelain").splitlines():
        path = pathlib.Path(line.removeprefix("worktree "))
        if line.startswith("worktree ") and path.parent == SHOPS.parent / "worktrees" and path.name.startswith("repo-"):
            git(repo, "worktree", "remove", "--force", str(path))


def busy(port):
    with socket.socket() as s:
        s.settimeout(0.5)
        return s.connect_ex(("127.0.0.1", port)) == 0


class DevBuddy:
    """One DevBuddy page on one shop, with fresh demo data."""

    approves = {"proof"}  # yes to the proof of a fix only, never to installing something
    keeps_key = False  # no AI in this benchmark

    def __init__(self, shop, repo, database, env, port):
        self.port, self.repo, self.shop = port, repo, shop
        self.token, self.events, self.output = None, [], []
        for p in (port, SHOP_PORT[shop]):
            if busy(p):
                raise RuntimeError(f"port {p} is in use; stop that program first")
        full = {**os.environ, **env}
        if not self.keeps_key:
            full.pop("GOOGLE_API_KEY", None)
        command = f'java -jar "{JAR}" ui --no-browser --port {port} --repo "{repo}"'
        self.process = subprocess.Popen([*PS, str(ROOT / "tools/shops/start-shop.ps1"), "-Shop", shop, "-Repo", str(repo), "-Database", database,
                                         "-Command", command], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                        text=True, errors="replace", env=full)
        threading.Thread(target=self._read, daemon=True).start()

    def open(self):
        until = time.time() + 150
        while not self.token:
            if self.process.poll() is not None or time.time() > until:
                raise RuntimeError("DevBuddy did not start: " + " ".join(self.output[-2:]))
            time.sleep(0.3)
        while not self.state().get("analysis"):
            if time.time() > until:
                raise RuntimeError("DevBuddy did not open the shop")
            time.sleep(0.5)
        threading.Thread(target=self._listen, daemon=True).start()
        started = self.call("/repo/start", self.start_body())
        if not started.get("ok"):
            raise RuntimeError("the shop did not start: " + str(started)[:200])

    def start_body(self):
        return {"countRows": False}

    def _read(self):
        for line in self.process.stdout:
            found = re.search(r"/#([\w-]{20,})", line)
            if found:
                self.token = found.group(1)
            else:
                self.output.append(line.strip())

    def _request(self, path, body=None):
        return urllib.request.Request(f"http://127.0.0.1:{self.port}{path}", None if body is None else json.dumps(body).encode(),
                                      {"X-DevBuddy-Token": self.token, "Content-Type": "application/json"})

    def call(self, path, body=None):
        try:
            with urllib.request.urlopen(self._request(path, body), timeout=180) as r:
                return json.loads(r.read().decode())
        except urllib.error.HTTPError as e:
            return {"http": e.code, "text": e.read().decode(errors="replace")[:200]}

    def state(self):
        return self.call("/repo/state")

    def _listen(self):
        try:
            with urllib.request.urlopen(self._request("/events"), timeout=600) as r:
                for line in r:
                    line = line.decode(errors="replace").strip()
                    if line.startswith("data:"):
                        event = json.loads(line[5:])
                        self.events.append(event)
                        if event["type"] == "approval":
                            self.call("/approve", {"id": event["id"], "yes": event["kind"] in self.approves})
        except (OSError, ValueError):
            pass

    def ask(self, path, body, answer_type, limit):
        first = len(self.events)
        accepted = self.call(path, body)
        if accepted.get("accepted") is False or "http" in accepted:
            return {"error": str(accepted)[:200], "result": "NOT RUN", "why": str(accepted)[:200]}
        until = time.time() + limit
        while time.time() < until:
            found = [e for e in self.events[first:] if e["type"] == answer_type]
            if found and not self.state().get("checkRunning"):
                return found[0]
            time.sleep(0.4)
        steps = [e.get("text", "")[:160] for e in self.events[first:] if e["type"] in ("notice", "repo_progress", "error")]
        return {"setup": f"no answer within {limit} s", "steps": steps[-12:]}

    def answer(self, case):
        common = {"method": "GET", "path": case["page"], "levels": case["levels"]}
        if "fix" not in case:
            return self.ask("/repo/check", {**common, "secondsPerLevel": SECONDS, "targetP95Ms": 2000}, "quick_check_done", 240)
        a = self.state()["analysis"]
        return self.ask("/prove", {**common, "ref": case["fix"], "addresses": case["addresses"], "secondsPerLevel": FIX_SECONDS, "targetP95Ms": 1000,
                                   "command": a["startCommandDisplay"], "testCommand": a["stacks"][0]["testCommand"],
                                   "baseUrl": a["suggestedBaseUrl"]}, "proof", 300)

    def close(self):
        """Stops only this DevBuddy (found by its port) and what it started; start-shop.ps1 then removes its database."""
        find = f"(Get-CimInstance Win32_Process -Filter \"Name='java.exe'\" | ? {{$_.CommandLine -match '--port {self.port} '}}).ProcessId"
        for pid in subprocess.run(["powershell", "-NoProfile", "-Command", find], capture_output=True, text=True).stdout.split():
            subprocess.run(["taskkill", "/F", "/T", "/PID", pid], capture_output=True)
        try:
            self.process.wait(60)
        except subprocess.TimeoutExpired:
            subprocess.run(["taskkill", "/F", "/T", "/PID", str(self.process.pid)], capture_output=True)


def on_battery():
    class Power(ctypes.Structure):
        _fields_ = [("line", ctypes.c_byte), ("flag", ctypes.c_byte), ("percent", ctypes.c_byte), ("saver", ctypes.c_byte),
                    ("life", ctypes.c_ulong), ("full", ctypes.c_ulong)]
    p = Power()
    return bool(ctypes.windll.kernel32.GetSystemPowerStatus(ctypes.byref(p))) and p.line == 0


def stay_awake():
    """Windows doesn't go to sleep by itself until this program ends. Closing the lid still can."""
    ctypes.windll.kernel32.SetThreadExecutionState(0x80000000 | 0x1 | 0x2)


def main():
    o = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    o.add_argument("--rounds", type=int, default=3)
    o.add_argument("--database", choices=("postgres", "sqlite"), default="postgres")
    o.add_argument("--only", default="", help="beginnings of case names, separated by commas: go,flask-healthy")
    o.add_argument("--wait-for-power", action="store_true", help="on battery: wait until the laptop is plugged in, then start")
    o.add_argument("--port", type=int, default=19190)
    o.add_argument("--out", type=pathlib.Path, default=HERE / "results")
    a = o.parse_args()
    if not JAR.exists():
        sys.exit("Build DevBuddy first (see README.md of the project): " + str(JAR.relative_to(ROOT)) + " is missing.")
    if a.database == "postgres" and subprocess.run(["docker", "version"], capture_output=True).returncode != 0:
        sys.exit("Docker is not running. Start Docker Desktop, or use --database sqlite (skips the cases that need PostgreSQL).")
    cases = json.loads((HERE / "cases.json").read_text(encoding="utf-8"))
    cases = [c for c in cases if any(c["id"].startswith(w.strip()) for w in a.only.split(",")) and (a.database == "postgres" or c.get("needs") != "postgres")]
    if not cases:
        sys.exit("No case fits --only and --database.")
    stay_awake()
    if a.wait_for_power and on_battery():
        print("Waiting until the laptop is plugged in ...", flush=True)
        while on_battery():
            time.sleep(5)
    if on_battery():
        print("On battery: the laptop may slow down during the run. Plug it in for a fair result.", flush=True)
    groups = {}  # one DevBuddy for all cases with the same shop, branch and settings
    for c in cases:
        groups.setdefault((c["shop"], c["branch"], json.dumps(c.get("env", {}))), []).append(c)
    repos = {s: make_shop(s) for s in dict.fromkeys(c["shop"] for c in cases)}
    rows, began = [], time.time()
    a.out.mkdir(parents=True, exist_ok=True)
    about = {"Date": datetime.date.today().isoformat(), "DevBuddy": git(ROOT, "rev-parse", "--short", "HEAD").strip(),
             "Rounds": a.rounds, "Database": a.database}
    for number in range(1, a.rounds + 1):
        for (shop, branch, env), mine in groups.items():
            git(repos[shop], "switch", "-q", branch)
            buddy = None
            try:
                for c in mine:
                    t, battery = time.time(), on_battery()
                    try:
                        if not buddy:
                            buddy = DevBuddy(shop, repos[shop], a.database, json.loads(env), a.port)
                            buddy.open()
                        answer = buddy.answer(c)
                    except (RuntimeError, OSError, ValueError, KeyError) as e:
                        answer = {"setup": type(e).__name__ + ": " + str(e)}
                    outcome, said = score.judge(c, answer)
                    # what a person's folder must never see: a changed file or a forgotten copy
                    clean = not git(repos[shop], "status", "--porcelain").strip() and len(git(repos[shop], "worktree", "list").splitlines()) == 1
                    if outcome == score.SETUP:  # the next case gets a fresh DevBuddy
                        clean = True
                        if buddy:
                            buddy.close()
                        buddy = None
                        drop_copies(repos[shop])
                    rows.append({"id": c["id"], "round": number, "part": c["part"], "about": c["about"], "expect": c["expect"], "outcome": outcome,
                                 "said": said, "seconds": round(time.time() - t), "folderUnchanged": clean, "battery": battery or on_battery(),
                                 "answer": answer})
                    print(f"{number}/{a.rounds} {c['id']:24} {outcome.upper():12} {said[:140]} ({rows[-1]['seconds']} s)"
                          + ("" if clean else "  FOLDER CHANGED"), flush=True)
            finally:
                if buddy:
                    buddy.close()
                git(repos[shop], "switch", "-q", "main")
            low = sum(r["battery"] for r in rows)
            about["Power"] = f"battery for {low} of {len(rows)} runs" if low else "mains"
            about["Full speed"] = ", ".join(sorted({r["answer"]["fullSpeed"] for r in rows if "fullSpeed" in r["answer"]})) or "not known"
            about["Minutes"] = round((time.time() - began) / 60)
            about["Shop folders left unchanged"] = "yes" if all(r["folderUnchanged"] for r in rows) else "NO"
            (a.out / "results.json").write_text(json.dumps({"about": about, "rows": rows}, indent=1), encoding="utf-8")
            (a.out / "REPORT.md").write_text(score.report(rows, about), encoding="utf-8")
    print("\n" + score.report(rows, about).split("## Every case")[0])
    print("Report:", a.out / "REPORT.md")
    sys.exit(3 if any(r["outcome"] == score.SETUP for r in rows) else 0)


if __name__ == "__main__":
    main()
