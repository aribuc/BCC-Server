"""Calls into the root helper `bcc-priv` (via sudo). Only fixed sub-commands exist there."""
import json
import subprocess

from . import config


class PrivError(RuntimeError):
    pass


def run(*args: str, stdin: str = "", timeout: int = 120) -> str:
    cmd = (["sudo", "-n"] if config.USE_SUDO else []) + [config.PRIV, *args]
    try:
        p = subprocess.run(cmd, input=stdin, capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired as e:
        raise PrivError("Zeitüberschreitung") from e
    if p.returncode != 0:
        raise PrivError((p.stderr or p.stdout).strip() or f"Fehler ({p.returncode})")
    return p.stdout


def run_json(*args: str, stdin: str = "", timeout: int = 60):
    out = run(*args, stdin=stdin, timeout=timeout)
    return json.loads(out) if out.strip() else None


def ok(*args: str, stdin: str = "") -> bool:
    try:
        run(*args, stdin=stdin)
        return True
    except PrivError:
        return False
