"""The server's own screen during the setup: QR code, address, code and what is going on. Fits into 80 x 25 characters.

  screen.py /dev/tty1      bcc-setup-screen.service (stick): takes the console, no login prompt until the setup is finished
  screen.py --terminal     deploy/setup.sh on somebody's own Debian: the same in the terminal; Ctrl+C only closes the view

The wizard writes what is shown to /run/bcc-setup/screen.json (machine.show).
"""
import json
import os
import signal
import subprocess
import sys
import textwrap
import time

VIEW = "/run/bcc-setup/screen.json"
QUIET = 4                                              # white border around the code, in modules
# colours of the Linux console, taken from web/packages/ui/src/theme.css (dark)
PALETTE = {0: "16131e", 1: "f2b8b5", 2: "6dd58c", 3: "ffc65c", 5: "cdbbff", 7: "c4c3cb", 15: "ffffff"}
BOLD, SOFT, ACCENT, OK, BAD = "1;37", "0;37", "0;35", "0;32", "0;31"


def matrix(text: str) -> list[list[bool]]:
    """True = dark. Through stdin: the setup code must not stand in the process list."""
    p = subprocess.run(["qrencode", "-t", "ASCII", "-m", "0", "-l", "L", "-o", "-"], input=text, capture_output=True, text=True, timeout=10)
    return [[line[i] == "#" for i in range(0, len(line), 2)] for line in p.stdout.splitlines() if line]


def draw_qr(m: list[list[bool]], scale: int) -> list[str]:
    """One module = scale columns x scale half rows, so it is square with every console font (about 1:2)."""
    n = len(m) + 2 * QUIET

    def dark(y, x):
        y, x = y // scale - QUIET, x - QUIET
        return 0 <= y < len(m) and 0 <= x < len(m) and m[y][x]
    out = []
    for row in range(0, n * scale, 2):
        line = ""
        for x in range(n):
            up, down = dark(row, x), dark(row + 1, x) or row + 1 >= n * scale
            line += (" " if up and down else "▄" if up else "▀" if down else "█") * scale
        out.append(line)
    return out


def left_text(seconds: int) -> str:
    if seconds < 75:
        return "gleich geschafft"
    m = round(seconds / 60)
    return f"noch etwa {m} Minuten" if m < 90 else f"noch etwa {round(m / 60)} Stunden"


def words(v: dict) -> tuple[list[tuple[str, str]], str]:
    """-> lines beside the code as (style, text), and the sentence at the bottom"""
    stage, run = v.get("stage"), v.get("run") or {}
    how = [(BOLD, "So geht es weiter"), ("", ""), (SOFT, "1  Verbinde dein Handy mit dem"), (SOFT, "   WLAN zu Hause."), (SOFT, "2  Scanne den Code mit der Kamera."),
           (SOFT, "3  Beantworte die Fragen am Handy."), ("", ""), (SOFT, "Oder am PC im Browser öffnen:"), (ACCENT, v.get("address", "")),
           (ACCENT, "Code  " + v.get("pretty", ""))]
    if stage in ("run", "restart"):
        how[0] = (BOLD, "Der Server richtet sich ein")
        how[2:6] = [(SOFT, "Das Handy darfst du weglegen."), (SOFT, "Bitte nicht ausschalten."), ("", ""), (SOFT, "Zurück zur Seite: Code scannen")]
        if run.get("need"):
            return [(BOLD, "Der Server braucht dich kurz"), ("", ""), (SOFT, "Scanne den Code mit dem Handy"), (SOFT, "und gib dort ein, was fehlt."), *how[6:]], "Es fehlt noch eine Eingabe am Handy."
        if run.get("error"):
            return [(BAD, "Da hat etwas nicht geklappt"), ("", ""), (SOFT, "Scanne den Code mit dem Handy."), (SOFT, "Dort steht, was du tun kannst."), *how[6:]], run["error"]["text"]
        return how, run.get("text", "")
    if stage == "finish":
        return [(OK, "Dein Server ist fertig!"), ("", ""), (SOFT, "Zum Schluss: Scanne den Code und"), (SOFT, "speichere den Notfall-Zettel."), *how[6:]], "Fast geschafft: Es fehlt nur noch der Notfall-Zettel."
    if stage == "gone":
        return [(OK, "Dein Server ist fertig!")], "Der Einrichtungs-Assistent räumt sich weg …"
    return how, "Der Server wartet auf dich."


def render(v: dict, cols: int, rows: int) -> list[list[tuple[str, str]]]:
    """-> one list of (style, text) per row; never wider or higher than the screen"""
    cols, rows = max(40, cols), max(12, rows)
    out: list[list[tuple[str, str]]] = []
    if v.get("problem") or not v.get("url"):
        text = {"cable": ("Es steckt noch kein Netzwerkkabel.", "Verbinde den Server mit einem Netzwerkkabel mit deinem Router. Danach geht es von selbst weiter."),
                "address": ("Der Router hat dem Server noch keine Adresse gegeben.",
                            "Das dauert manchmal eine Minute. Bleibt es dabei: Steckt das Kabel wirklich im Router? Ist der Router an? Ein anderes Kabel oder eine andere Buchse hilft oft.")}
        head, body = text.get(v.get("problem") or "", ("Der Server startet …", "Einen Moment bitte."))
        out = [[], [(ACCENT, "BCC-Server")], []] + [[(BOLD, x)] for x in textwrap.wrap(head, cols - 6)] + [[]] + [[(SOFT, x)] for x in textwrap.wrap(body, min(66, cols - 6))]
        run = v.get("run") or {}
        if run.get("text"):
            out += [[], [(SOFT, run["text"][:cols - 6])]]
        return [[(SOFT, "   ")] + x if x else x for x in out][:rows]
    m = v["matrix"]
    size = len(m) + 2 * QUIET
    side, bottom = words(v)
    foot = 4 if v.get("stage") in ("run", "restart") else 2
    scale = next((s for s in range(8, 1, -1) if size * s + 40 <= cols and (size * s + 1) // 2 + foot + 1 <= rows), 1)
    qr = draw_qr(m, scale)
    wide = size * scale
    if cols - wide < 38:                                 # narrow window: text below the code
        out = [[(BOLD, x)] for x in qr] + [[], [(ACCENT, v["address"]), (SOFT, "   Code "), (ACCENT, v["pretty"])]]
    else:
        top = max(1, (len(qr) - len(side) - 2) // 2)
        lines = [[]] * top + [[(ACCENT, "BCC-Server")], []] + [[(s or SOFT, t[:cols - wide - 4])] if t else [] for s, t in side]
        for i in range(max(len(qr), len(lines))):
            out.append([(BOLD, qr[i] if i < len(qr) else " " * wide), (SOFT, "   ")] + (lines[i] if i < len(lines) else []))
    out = out[:rows - foot]
    out.append([])
    run = v.get("run") or {}
    if v.get("stage") in ("run", "restart"):
        n = min(cols - 6, 100)
        full = round(n * run.get("percent", 0) / 100)
        out.append([(SOFT, "  "), (ACCENT, "█" * full), (SOFT, "░" * (n - full))])
        note = "angehalten" if run.get("error") or run.get("need") else left_text(run.get("left", 0))
        out.append([(SOFT, "  "), (BOLD, f"{int(run.get('percent', 0))} %"), (SOFT, f"  {note}  ·  {bottom}"[:cols - 10])])
    else:
        out.append([(SOFT, "  "), (OK if v.get("stage") in ("finish", "gone") else SOFT, bottom[:cols - 4])])
    return out[:rows]


def paint(lines: list[list[tuple[str, str]]], rows: int) -> str:
    """Writes over the old picture instead of clearing first: no flicker."""
    s = "\x1b[?25l\x1b[H"
    for i in range(rows):
        s += "".join(f"\x1b[{style};40m{text}" for style, text in (lines[i] if i < len(lines) else [])) + "\x1b[0;37;40m\x1b[K" + ("\r\n" if i < rows - 1 else "")
    return s


def load() -> dict:
    try:
        with open(VIEW) as f:
            v = json.load(f)
        if v.get("url"):
            v["matrix"] = matrix(v["url"])
        return v
    except (OSError, ValueError, subprocess.SubprocessError):
        return {}


def console(fd: int) -> None:
    """The real screen: our colours, never dark, no kernel messages in between, big letters on a big screen."""
    # the text console only: 16 colours can be set, ESC[9;0] and ESC[14;0] switch the screen saver off
    os.write(fd, ("".join(f"\x1b]P{i:X}{c}" for i, c in PALETTE.items()) + "\x1b[9;0]\x1b[14;0]\x1b[2J").encode())
    for cmd in (["chvt", "1"], ["dmesg", "--console-off"], ["systemctl", "mask", "--runtime", "autovt@.service"]):
        subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=20, check=False)
    if os.get_terminal_size(fd).columns >= 200:
        subprocess.run(["setfont", "-d", "-C", os.ttyname(fd)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=20, check=False)


def main(argv: list[str]) -> int:
    terminal = argv == ["--terminal"]
    fd = sys.stdout.fileno() if terminal else os.open(argv[0] if argv else "/dev/tty1", os.O_RDWR | os.O_NOCTTY)

    def bye(*_):
        os.write(fd, b"\x1b[0m\x1b[?25h" + (b"\r\n" if terminal else b"\x1b]R\x1b[2J\x1b[H"))
        os._exit(0)
    signal.signal(signal.SIGTERM, bye)
    signal.signal(signal.SIGINT, bye)
    if terminal:
        os.write(fd, b"\x1b[2J")
    else:
        console(fd)
    old, painted, stamp, view, missing = None, 0.0, None, {}, 0
    while True:
        try:
            now = os.stat(VIEW).st_mtime_ns
            missing = 0
        except OSError:
            now, missing = None, missing + 1
        if now != stamp or not view:
            stamp, view = now, load()
        try:
            size = os.get_terminal_size(fd)
        except OSError:                 # no real terminal: ssh without one, or the output goes into a file
            size = os.terminal_size((80, 40))
        if terminal and (view.get("stage") == "gone" or missing > 5):
            os.write(fd, b"\x1b[2J\x1b[H")
            os.write(fd, ("Der Assistent ist fertig und hat sich weggeräumt." if view.get("stage") == "gone" else "Der Assistent ist beendet.").encode())
            bye()
        lines = render(view, size.columns, size.lines)
        if (lines, size) != old or time.monotonic() - painted > 10:      # now and then again: something else may have written here
            os.write(fd, paint(lines, size.lines).encode())
            old, painted = (lines, size), time.monotonic()
        time.sleep(0.5)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
