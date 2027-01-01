"""The server's own screen during the setup: QR code, address, code and what is going on. Fits into 80 x 25 characters.

  screen.py /dev/tty1      bcc-setup-screen.service (stick): takes the console, no login prompt until the setup is finished
  screen.py --terminal     deploy/setup.sh on somebody's own Debian: the same in the terminal; Ctrl+C only closes the view

The wizard writes what is shown to /run/bcc-setup/screen.json (machine.show).
"""
import glob
import json
import os
import re
import select
import signal
import subprocess
import sys
import textwrap
import time
import tty

VIEW = "/run/bcc-setup/screen.json"
WLAN = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "bcc-wlan")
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
        return "almost there"
    m = round(seconds / 60)
    return f"about {m} minutes left" if m < 90 else f"about {round(m / 60)} hours left"


def words(v: dict) -> tuple[list[tuple[str, str]], str]:
    """-> lines beside the code as (style, text), and the sentence at the bottom"""
    stage, run = v.get("stage"), v.get("run") or {}
    how = [(BOLD, "What to do now"), ("", ""), (SOFT, "1  Connect your phone to your"), (SOFT, "   Wi-Fi at home."), (SOFT, "2  Scan the code with the camera."),
           (SOFT, "3  Answer the questions there."), ("", ""), (SOFT, "Or open this in a browser on a PC:"), (ACCENT, v.get("address", "")),
           (ACCENT, "Code  " + v.get("pretty", ""))]
    if stage in ("run", "restart"):
        how[0] = (BOLD, "The server is being set up")
        how[2:6] = [(SOFT, "You can put the phone away."), (SOFT, "Please do not turn it off."), ("", ""), (SOFT, "Back to the page: scan the code")]
        if run.get("need"):
            return [(BOLD, "The server needs you briefly"), ("", ""), (SOFT, "Scan the code with your phone"), (SOFT, "and type in what is missing."), *how[6:]], "Something has to be typed in on the phone."
        if run.get("error"):
            return [(BAD, "Something did not work"), ("", ""), (SOFT, "Scan the code with your phone."), (SOFT, "It tells you what you can do."), *how[6:]], run["error"]["text"]
        return how, run.get("text", "")
    if stage == "finish":
        return [(OK, "Your server is ready!"), ("", ""), (SOFT, "One last thing: scan the code and"), (SOFT, "save the emergency sheet."), *how[6:]], "Almost done: only the emergency sheet is missing."
    if stage == "gone":
        return [(OK, "Your server is ready!")], "The setup assistant tidies itself away …"
    return how, "The server is waiting for you."


def wlan() -> dict:
    """-> {"card": is there one Linux can use, "kept": name of the chosen network}"""
    kept = ""
    for path in glob.glob("/etc/wpa_supplicant/wpa_supplicant-*.conf"):
        try:
            kept = bytes.fromhex(re.search(r"ssid=([0-9a-f]+)", open(path).read())[1]).decode(errors="replace")
        except (OSError, TypeError, ValueError):
            continue
    return {"card": bool(glob.glob("/sys/class/net/*/phy80211")), "kept": "".join(c if c.isprintable() else "?" for c in kept)}


def render(v: dict, cols: int, rows: int) -> list[list[tuple[str, str]]]:
    """-> one list of (style, text) per row; never wider or higher than the screen"""
    cols, rows = max(40, cols), max(12, rows)
    out: list[list[tuple[str, str]]] = []
    if v.get("problem") or not v.get("url"):
        text = {"cable": ("No network cable is plugged in yet.", "Connect the server to your router with a network cable. Then it goes on by itself."),
                "address": ("The router has not given the server an address yet.",
                            "This sometimes takes a minute. If it stays like this: is the cable really plugged into the router? Is the router on? Another cable or another socket often helps.")}
        w = v.get("wlan") or {}
        if w.get("kept"):
            text["cable"] = (f"The server is connecting to the Wi-Fi “{w['kept']}” …", "One moment please. If it stays like this: is the router on? As soon as it is there, it goes on by itself.")
        elif w.get("late") and not w["card"]:
            text["cable"] = (text["cable"][0], text["cable"][1] + " Wi-Fi does not work on this computer: it has no Wi-Fi card that the server knows. "
                             "If it has no socket for the cable, a USB network adapter helps.")
        head, body = text.get(v.get("problem") or "", ("The server is starting …", "One moment please."))
        if v.get("problem") and w.get("card"):
            body += " For another Wi-Fi or a new password: press the W key."
        out = [[], [(ACCENT, "BCC-Server")], []] + [[(BOLD, x)] for x in textwrap.wrap(head, cols - 6)] + [[]] + [[(SOFT, x)] for x in textwrap.wrap(body, min(66, cols - 6))]
        run = v.get("run") or {}
        if run.get("text"):
            out += [[], [(SOFT, run["text"][:cols - 6])]]
        return [[(SOFT, "   ")] + x if x else x for x in out][:rows]
    m = v["matrix"]
    size = len(m) + 2 * QUIET
    side, bottom = words(v)
    if v.get("stage") == "ask" and (v.get("wlan") or {}).get("kept"):
        bottom += "  Anderes WLAN: Taste W"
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
    tty.setcbreak(fd)


def key(fd: int, seconds: float) -> str:
    try:
        return os.read(fd, 64).decode(errors="ignore").lower() if select.select([fd], [], [], seconds)[0] else ""
    except OSError:
        time.sleep(seconds)
        return ""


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
    old, painted, stamp, view, missing, pressed, alone = None, 0.0, None, {}, 0, "", time.monotonic()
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
            os.write(fd, ("The assistant is done and has tidied itself away." if view.get("stage") == "gone" else "The assistant has ended.").encode())
            bye()
        if not terminal:
            w = wlan()
            if view.get("problem") != "cable" or w["kept"]:
                alone = time.monotonic()
            w["late"] = time.monotonic() - alone > 8         # before that a card may still be waking up
            # no cable for a while and no WLAN chosen yet: ask for it. Later only when somebody wants to.
            if w["card"] and (w["late"] or "w" in pressed and (view.get("problem") or view.get("stage") == "ask")):
                subprocess.run([sys.executable, "-I", WLAN] + (["--until-online"] if view.get("problem") else []), stdin=fd, stdout=fd, stderr=subprocess.DEVNULL, check=False)
                old, alone = None, time.monotonic()
        lines = render(view if terminal else {**view, "wlan": w}, size.columns, size.lines)
        if (lines, size) != old or time.monotonic() - painted > 10:      # now and then again: something else may have written here
            os.write(fd, paint(lines, size.lines).encode())
            old, painted = (lines, size), time.monotonic()
        if terminal:
            time.sleep(0.5)
        else:
            pressed = key(fd, 0.5)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
