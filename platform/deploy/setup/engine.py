"""The way through the setup: what was asked, which step runs, what comes next.

Everything needed to go on after a restart or a power cut is in <folder>/state.json (root only):
  {"v": 1, "code": setup code, "mode": "stick" | "own" | "change", "stage": "ask" | "run" | "finish",
   "draft": choices so far, "plan": confirmed choices (plan.freeze) | null, "done": [finished steps], "error": {"step", "text"} | null,
   "notes": [sentences for the last page], "started": time}
The PIN lies beside it (<folder>/pin) until the account is made, so that nobody has to type it twice. Keys of a backup or of an old disk are only
kept in memory: they open everything. After a restart they are missing on purpose; the page hands them over again.
"""
import json
import os
import threading
import time

import channel
import disks as dk
import plan as pl
from plan import Bad

# step -> (title, usual duration in seconds, secrets it reads from stdin)
STEPS = {
    "to-disk": ("Copying the system onto the disk", 210, ()),
    "restart": ("Restart", 75, ()),
    "packages": ("Checking the programs", 5, ()),
    "base": ("Setting up the basics", 15, ()),
    "disks": ("Preparing the disks", 40, ("naskey",)),
    "restore": ("Bringing the backup back", 600, ("backupkey",)),
    "containers": ("Downloading the programs", 150, ()),
    "web": ("Building the websites", 180, ()),
    "install": ("Setting up the server", 150, ()),
    "apps": ("Getting the apps ready", 15, ()),
    "admin": ("Creating your account", 6, ("pin",)),
    "finish": ("Final check", 25, ()),
}


def steps_for(plan: dict, websites: bool = True) -> list[str]:
    """websites = the built websites are part of the payload (always on the stick, not in a copy from GitHub)."""
    out = ["to-disk", "restart"] if plan["mode"] == "stick" else []
    out += ["packages", "base"]
    if plan["kind"] != "change" or plan["backup"] or plan.get("raid"):
        out.append("disks")
    if plan["kind"] == "restore":
        out.append("restore")
    out.append("containers")
    if not websites:
        out.append("web")
    out.append("install")
    if plan["kind"] != "change":
        out.append("apps")
    if plan["kind"] == "new":
        out.append("admin")
    return out + ["finish"]


class Engine:
    def __init__(self, machine, folder: str):
        self.m, self.folder = machine, folder
        self.lock = threading.RLock()
        self.wake = threading.Condition(self.lock)
        self.secrets: dict[str, str] = {}
        self.thread: threading.Thread | None = None
        self.run = {"step": None, "percent": 0, "text": "", "need": [], "since": 0.0}
        self.planned = self.real = 0.0                   # seconds of the finished steps, as expected and as measured
        self.disks: list[dict] = []
        self.sources: list[dict] = []
        self.scanning = False
        self.versions: dict | None = None                # answer of "restore.sh check"
        self.the_sheet: dict | None = None
        self.gone = self.restarting = False
        self.unfinished: dict | None = None              # choices of a try that was given up: its disks are closed before the next look
        self.contact = time.time()                       # last message with the right code
        os.makedirs(folder, mode=0o700, exist_ok=True)
        self.s = self._load() or {"v": 1, "code": channel.new_code(), "mode": machine.mode(), "stage": "ask", "draft": pl.clean({}),
                                  "plan": None, "done": [], "error": None, "notes": [], "started": int(time.time())}
        if self.s["mode"] == "change" and self.s["stage"] == "ask":
            self.s["draft"] = {**pl.clean({}), "kind": "change", "parts": machine.current()["parts"]}
        if self.s["stage"] == "run":
            try:
                with open(os.path.join(folder, "pin")) as f:
                    self.secrets["pin"] = f.read()
            except OSError:
                pass
        self._save()

    # ------------------------------------------------------------ state file
    def _load(self) -> dict | None:
        try:
            with open(os.path.join(self.folder, "state.json")) as f:
                s = json.load(f)
            return s if s.get("v") == 1 and channel.normalise(s.get("code")) else None
        except (OSError, ValueError, AttributeError):
            return None

    def _save(self) -> None:
        self._write("state.json", json.dumps(self.s, ensure_ascii=False, indent=1))

    def _write(self, name: str, text: str) -> None:
        path = os.path.join(self.folder, name)
        with os.fdopen(os.open(path + ".new", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w") as f:
            f.write(text)
            f.flush()
            os.fsync(f.fileno())
        os.replace(path + ".new", path)

    def _keep_pin(self) -> None:
        if "pin" in self.secrets and "pin" in self._wanted():
            self._write("pin", self.secrets["pin"])

    def _drop_pin(self) -> None:
        """Written over first: on a hard disk a deleted file could still be read."""
        try:
            with open(os.path.join(self.folder, "pin"), "r+b") as f:
                f.write(b"0" * os.fstat(f.fileno()).st_size)
                f.flush()
                os.fsync(f.fileno())
            os.remove(f.name)
        except FileNotFoundError:
            pass

    def new_code(self) -> str:
        with self.lock:
            self.s["code"] = channel.new_code()
            self._save()
            return self.s["code"]

    # ------------------------------------------------------------ start of the program
    def begin(self) -> None:
        """Go on where it stopped: ask, or do the next step."""
        with self.lock:
            if self.s["stage"] == "run":
                if self.s["mode"] == "stick" and not self.m.live:      # to-disk.sh ended with the restart into this system
                    self.s["done"] = list(dict.fromkeys(self.s["done"] + ["to-disk", "restart"]))
                self.s["error"] = None
                self._save()
                self._go()
        self.rescan()

    @property
    def system_ready(self) -> bool:
        """The system is already where it belongs: own Debian, or after the restart."""
        return self.s["mode"] != "stick" or not self.m.live

    def rescan(self) -> None:
        with self.lock:
            if self.scanning or self.thread:
                return
            self.scanning = True
        threading.Thread(target=self._scan, daemon=True).start()

    def _scan(self) -> None:
        found, sources = [], []
        try:
            if self.unfinished:
                self.m.release(self.unfinished)
                self.unfinished = None
            found = self.m.disks()
            by = {d["id"]: d for d in found}
            for x in self.m.sources() if self.s["mode"] != "change" else []:
                d = by.get(x.get("disk")) or next((d for d in found if self.m.same_disk(d, x)), None)
                if d:
                    d["content"] = {**d["content"], "what": "bcc-backup", "text": "Backup eines BCC-Servers", "keep": False, "locked": False}
                    sources.append({**x, "disk": d["id"], "model": d["model"], "size_text": d["size_text"]})
        except Exception as e:  # noqa: BLE001 - the page says that nothing was found, the reason is in the log
            self.m.log(f"disks: {type(e).__name__}: {e}")
        with self.lock:
            self.disks, self.sources, self.scanning = found, sources, False

    # ------------------------------------------------------------ what the page shows
    def view(self) -> dict:
        with self.lock:
            s, stage = self.s, "gone" if self.gone else "restart" if self.restarting else self.s["stage"]
            out = {"mode": s["mode"], "ready": self.system_ready, "stage": stage, "name": (s["plan"] or s["draft"])["name"]}
            if stage == "ask":
                source = s["draft"]["source"] or (self.sources[0]["disk"] if self.sources else None)
                out.update(draft=s["draft"], scanning=self.scanning, disks=self.disks, sources=self.sources, have=sorted(self.secrets),
                           suggest={"new": dk.suggest(self.disks, None, self.system_ready),
                                    "restore": dk.suggest(self.disks, source, self.system_ready) if source else None},
                           raid={"new": dk.raid(self.disks, None, self.system_ready), "restore": dk.raid(self.disks, source, self.system_ready) if source else None},
                           versions=self.versions, ram=self.m.ram(), min={"system": dk.MIN_SYSTEM, "both": dk.MIN_BOTH})
                if s["mode"] == "change":
                    out["current"] = self.m.current()
            elif stage in ("run", "restart"):
                out["run"] = self._progress()
            elif stage == "finish":
                out.update(kind=s["plan"]["kind"], notes=s["notes"])
            return out

    def _progress(self) -> dict:
        p, all_ = self.s["plan"], self._steps()
        cost = {x: self._seconds(x) for x in all_}
        done = [x for x in all_ if x in self.s["done"]]
        step = "restart" if self.restarting else self.run["step"]
        part = cost.get(step, 0) * self.run["percent"] / 100 if step and step not in done else 0
        total = sum(cost.values()) or 1
        past = sum(cost[x] for x in done) + part
        pace = min(3.0, max(0.5, self.real / self.planned)) if self.planned > 20 else 1.0
        return {"kind": p["kind"], "percent": min(99, round(100 * past / total, 1)), "left": round((total - past) * pace), "step": step,
                "text": self.run["text"], "need": self.run["need"], "wants": [x for x in self._wanted() if x not in self.secrets],
                "steps": [{"id": x, "title": STEPS[x][0], "state": "done" if x in done else "now" if x == step else "open"} for x in all_],
                "error": self.s["error"], "keep_stick": p["mode"] == "stick"}

    def _seconds(self, step: str) -> int:
        if step == "restore" and self.s["plan"]["needed"]:
            return 60 + int(self.s["plan"]["needed"] / 70_000_000)
        if step == "packages" and self.s["mode"] == "own":
            return 240
        return STEPS[step][1]

    def _steps(self) -> list[str]:
        return steps_for(self.s["plan"], self.m.websites())

    def _wanted(self) -> list[str]:
        """Secrets that open steps will read."""
        return [x for step in self._steps() if step not in self.s["done"] for x in STEPS[step][2] if self._uses(x)]

    def _uses(self, secret: str) -> bool:
        return secret != "naskey" or bool(self.s["plan"].get("naskey"))

    # ------------------------------------------------------------ what the page sends
    def _asking(self) -> None:
        if self.s["stage"] != "ask" or self.thread:
            raise Bad("The setup is already running.")

    def draft(self, raw: dict) -> None:
        with self.lock:
            self._asking()
            d = pl.clean(raw)
            if self.s["mode"] == "change":
                d["kind"] = "change"
            if d["source"] != self.s["draft"]["source"]:
                self.versions = None
            self.s["draft"] = d
            self._save()

    def check_key(self, what: str, disk: str, key: str) -> dict:
        """Does the typed key fit? Backup: also which nights it holds."""
        e = pl.check_secret(what, key)
        if e:
            raise Bad(e)
        with self.lock:
            self._asking()
            if self.scanning or not any(d["id"] == disk for d in self.disks):
                raise Bad("The disk is gone. Is its cable still plugged in?")
            source = next((x for x in self.sources if x["disk"] == disk), None)
        if what == "naskey":
            if not self.m.check_nas_key(disk, key):
                raise Bad("The key does not fit this disk. Have another close look: 8 groups of 5 characters.")
            with self.lock:
                self.secrets["naskey"] = key
            return {}
        if not source:
            raise Bad("There is no backup on this disk.")
        r = self.m.check_backup(source["id"], key)
        if not r.get("ok"):
            raise Bad(str(r.get("error") or "The backup cannot be opened."))
        if not r.get("versions"):
            raise Bad("Nothing has been saved in this backup yet.")
        with self.lock:
            self.secrets["backupkey"] = key
            self.versions = {"disk": disk, "list": r["versions"][:400], "server": r.get("server") or {}}
        return {"versions": self.versions}

    def _need(self, plan: dict) -> int:
        v = next((v for v in (self.versions or {}).get("list", []) if v["name"] == plan["version"]), None)
        return int(v.get("needed") or v.get("size") or 0) if v else 0

    def review(self, raw: dict) -> dict:
        with self.lock:
            d = pl.clean(raw)
            if self.scanning:
                raise Bad("I am looking at the disks right now. One moment please.")
            r = pl.review(d, self.disks, self.s["mode"], self._need(d), self.system_ready)
            r["missing"] = [x for x in pl.secrets_for(d, self.disks) if x not in self.secrets]
            return r

    def start(self, raw: dict, erase: list, serious: list, secrets: dict) -> None:
        """The one confirmation. The page names every disk that will be erased; it must be exactly what the check here says."""
        with self.lock:
            self._asking()
            d = pl.clean(raw)
            for k, v in (secrets or {}).items():
                self._take(k, v)
            r = self.review(d)
            if r["errors"]:
                raise Bad(r["errors"][0])
            if r["missing"]:
                raise Bad("Something is still missing. Please go back one step.")
            if d["kind"] == "restore" and not self._need(d) and not any(v["name"] == d["version"] for v in (self.versions or {}).get("list", [])):
                raise Bad("This backup does not exist.")
            want = {x["id"] for x in r["erase"]}
            if set(erase or []) != want or not {x["id"] for x in r["erase"] if x["serious"]} <= set(serious or []):
                raise Bad("Something has changed about the disks. Please look at the list once more.")
            for x in r["erase"]:
                disk = next(y for y in self.disks if y["id"] == x["id"])
                try:
                    dk.guard(self.disks, disk["id"], disk["serial"], disk["size"])
                except dk.Wrong as e:
                    raise Bad(str(e)) from e
            p = pl.freeze(d, self.disks, self.s["mode"], self._need(d))
            p["naskey"] = "naskey" in pl.secrets_for(d, self.disks)
            self.s.update(plan=p, draft=d, stage="run", error=None, notes=[], done=[x for x in self.s["done"] if x in ("to-disk", "restart")], started=int(time.time()))
            self._save()
            self._keep_pin()
            self._go()

    def _take(self, what: str, text) -> None:
        if what not in ("pin", "backupkey", "naskey"):
            raise Bad("Invalid input.")
        e = pl.check_secret(what, text)
        if e:
            raise Bad(("PIN: " if what == "pin" else "Key: ") + e)
        self.secrets[what] = text

    def give(self, secrets: dict) -> None:
        """The page hands over what the installed system does not know after the restart."""
        with self.lock:
            if self.s["stage"] != "run" or not isinstance(secrets, dict):
                raise Bad("This is not needed right now.")
            for k, v in secrets.items():
                self._take(k, v)
            self._keep_pin()
            self.wake.notify_all()

    def retry(self) -> None:
        with self.lock:
            if self.s["stage"] == "run" and self.s["error"]:
                for x in STEPS[self.s["error"]["step"]][2]:
                    self.secrets.pop(x, None)
                self.s["error"] = None
                self._save()
                self._go()

    def over(self) -> None:
        """Back to the questions after an error. Nothing is erased by this, and the installed system stays."""
        with self.lock:
            if self.s["stage"] != "run" or not self.s["error"] or self.thread:
                raise Bad("This is not possible right now.")
            self.unfinished = pl.environment(self.s["plan"])
            self.s.update(stage="ask", error=None, draft={**self.s["draft"], "page": "hello"})
            self._save()
        self.rescan()

    def sheet(self) -> dict:
        """Everything for the last page and the emergency sheet. The passwords on it are made now and only shown here."""
        with self.lock:
            if self.s["stage"] != "finish":
                raise Bad("The server is not ready yet.")
            if not self.the_sheet:
                try:
                    self.the_sheet = self.m.sheet(self.s["plan"])
                except Exception as e:  # noqa: BLE001 - the page asks again
                    self.m.log(f"sheet: {type(e).__name__}: {e}")
                    raise Bad("The emergency sheet could not be finished. Please reload the page.")
            return self.the_sheet

    def done(self) -> None:
        with self.lock:
            if self.s["stage"] != "finish":
                raise Bad("The server is not ready yet.")
            if self.gone:
                return
            self.gone = True
            self.secrets.clear()
            self.the_sheet = None
        self.m.clean_up(self.s["plan"])

    # ------------------------------------------------------------ the steps
    def _go(self) -> None:
        if not self.thread:
            self.thread = threading.Thread(target=self._work, daemon=True)
            self.thread.start()

    def _work(self) -> None:
        try:
            self._all_steps()
        except Exception as e:  # noqa: BLE001 - never stop silently
            self.m.log(f"engine: {type(e).__name__}: {e}")
            with self.lock:
                self.s["error"] = {"step": self.run["step"] or "finish", "text": "The assistant has tripped over an error of its own. Please try again."}
                self._save()
        finally:
            with self.lock:
                self.thread = None

    def _all_steps(self) -> None:
        plan = self.s["plan"]
        for step in self._steps():
            if step in self.s["done"]:
                continue
            if step == "restart":
                with self.lock:
                    self.restarting = True
                    self.run.update(step=step, percent=0, text="The server is restarting …")
                self.m.log("restart into the installed system")
                self.m.reboot()
                return
            reads = [x for x in STEPS[step][2] if self._uses(x)]
            with self.lock:
                self.run.update(step=step, percent=0, text=STEPS[step][0] + " …", since=time.monotonic())
                while any(x not in self.secrets for x in reads):
                    self.run["need"] = [x for x in reads if x not in self.secrets]
                    self.wake.wait()
                self.run["need"] = []
                stdin = "".join(self.secrets[x] + "\n" for x in reads)
                self.run["since"] = time.monotonic()
            error = self.m.step(step, pl.environment(plan), stdin, self._line)
            with self.lock:
                if error is not None:
                    self.s["error"] = {"step": step, "text": error or "Something went wrong."}
                    self._save()
                    return
                self.planned += self._seconds(step)
                self.real += time.monotonic() - self.run["since"]
                self.s["done"].append(step)
                for x in reads:
                    self.secrets.pop(x, None)
                self._save()
                if "pin" in reads:
                    self._drop_pin()
        with self.lock:
            self.s["stage"] = "finish"
            self.run.update(step=None, percent=100, text="")
            self._save()

    def _line(self, line: str) -> None:
        """One line of a step script: PROGRESS <0-100> <text> | WAIT <text> | INFO <text>"""
        word, _, rest = line.partition(" ")
        with self.lock:
            if word == "PROGRESS":
                n, _, text = rest.partition(" ")
                if n.isdigit():
                    self.run["percent"] = max(self.run["percent"], min(100, int(n)))
                    if text.strip():
                        self.run["text"] = text.strip()[:200]
            elif word == "WAIT":
                self.run["text"] = rest.strip()[:200]
            elif word == "INFO" and rest.strip():                  # something the person should know: stands on the last page
                self.m.log(line)
                if rest.strip()[:500] not in self.s["notes"] and len(self.s["notes"]) < 20:
                    self.s["notes"].append(rest.strip()[:500])
