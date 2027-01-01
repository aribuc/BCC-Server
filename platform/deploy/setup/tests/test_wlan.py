"""The WLAN dialog (deploy/bcc-wlan) and what the screen says about it. The radio itself is tried in stick/tests/runs.py (wlan)."""
import fcntl
import importlib.machinery
import importlib.util
import os
import pty
import struct
import sys
import termios
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import screen  # noqa: E402

SCAN = """BSS 02:00:00:00:00:01(on wlan0)
\tsignal: -71.00 dBm
\tSSID: Caf\\xc3\\xa9 Nachbar
\tRSN:\t * Version: 1
\t\t * Authentication suites: PSK SAE
BSS 02:00:00:00:00:02(on wlan0) -- associated
\tsignal: -80.00 dBm
\tSSID: Zuhause
\tRSN:\t * Authentication suites: PSK
BSS 02:00:00:00:00:03(on wlan0)
\tsignal: -40.00 dBm
\tSSID: Zuhause
\tWPA:\t * Authentication suites: PSK
BSS 02:00:00:00:00:04(on wlan0)
\tsignal: -30.00 dBm
\tSSID: Offen
BSS 02:00:00:00:00:05(on wlan0)
\tsignal: -30.00 dBm
\tSSID: Firma
\tRSN:\t * Authentication suites: IEEE 802.1X
BSS 02:00:00:00:00:06(on wlan0)
\tsignal: -30.00 dBm
\tSSID: \\x00\\x00\\x00
\tRSN:\t * Authentication suites: PSK
BSS 02:00:00:00:00:07(on wlan0)
\tsignal: -50.00 dBm
\tSSID: b\\x1b[2Jse
\tRSN:\t * Authentication suites: SAE
"""


def load():
    loader = importlib.machinery.SourceFileLoader("bcc_wlan", os.path.join(os.path.dirname(os.path.dirname(HERE)), "bcc-wlan"))
    m = importlib.util.module_from_spec(importlib.util.spec_from_loader("bcc_wlan", loader))
    loader.exec_module(m)
    return m


def test_the_list_has_every_network_once_and_only_usable_ones():
    m = load()
    assert [(m.shown(n), s) for n, s in m.networks(SCAN)] == [("Zuhause", -40.0), ("b?[2Jse", -50.0), ("Café Nachbar", -71.0)]
    assert m.networks("") == []


def test_what_is_saved():
    m = load()
    text = m.config("Büro \"1\"\n}".encode(), 'a"b#c\\d 12')
    assert "ssid=" + "Büro \"1\"\n}".encode().hex() + "\n" in text and 'psk="a"b#c\\d 12"\n' in text
    assert m.wrong("1234567") and m.wrong("x" * 64) and m.wrong("passwört1") and m.wrong("12345678\n") and not m.wrong("12345678")


def dialog(m, keys, *args):
    """Runs main() on a terminal of its own, sends the keys one by one -> (exit code, everything that was drawn)"""
    me, other = pty.openpty()
    fcntl.ioctl(other, termios.TIOCSWINSZ, struct.pack("HHHH", 25, 80, 0, 0))
    seen, old = [], (sys.stdin, sys.argv, os.geteuid)

    def read():
        try:
            while data := os.read(me, 65536):
                seen.append(data)
        except OSError:
            pass
    threading.Thread(target=read, daemon=True).start()

    def type_():
        for k in keys:
            time.sleep(0.4)
            os.write(me, k.encode())
    sys.stdin, sys.argv, os.geteuid = os.fdopen(other, "r+b", buffering=0), ["bcc-wlan", *args], lambda: 0
    threading.Thread(target=type_, daemon=True).start()
    try:
        code = m.main()
        time.sleep(0.2)
    finally:
        sys.stdin.close()
        sys.stdin, sys.argv, os.geteuid = old
        os.close(me)
    return code, b"".join(seen).decode(errors="replace")


def prepared(answers):
    m = load()
    m.cards, m.wake, m.online = lambda: ["wlan0"], lambda card: "", lambda card="": False
    m.sh = lambda *cmd, timeout=0: SCAN if cmd[0] == "iw" else ""
    m.tried = []
    m.join = lambda card, name, password: m.tried.append((card, name, password)) or answers.pop(0)
    m.time = type("T", (), {"sleep": staticmethod(lambda s: time.sleep(min(s, 0.1))), "monotonic": time.monotonic})
    return m


def test_choose_type_connect():
    m = prepared(["That did not work. Stimmt das Passwort?", ""])
    # second network, a too short password, more letters, wrong; then the right one with a typo corrected
    code, seen = dialog(m, ["\x1b[B", "\x1b[B", "\r", "abc", "\r", "defgh", "\r", "geheim12x", "\x7f", "\r"], "--until-online")
    cafe = "Café Nachbar".encode()
    assert code == 0 and m.tried == [("wlan0", cafe, "abcdefgh"), ("wlan0", cafe, "geheim12")]
    assert "8 to 63 characters" in seen and "That did not work" in seen and "Connected to “Café Nachbar”" in seen and "\x1b[2Jse" not in seen


def test_hidden_network_and_back():
    m = prepared([""])
    code, _ = dialog(m, ["\x1b[A", *["\x1b[B"] * 3, "\r", "Keller", "\r", "\x1b", *["\x1b[B"] * 3, "\r", "Keller", "\r", "12345678", "\r"])
    assert code == 0 and m.tried == [("wlan0", b"Keller", "12345678")]
    assert dialog(prepared([]), ["\x1b"])[0] == 0                # Esc leaves everything as it is


def test_a_cable_ends_it():
    m = prepared([])
    m.online = lambda card="": True
    assert dialog(m, [], "--until-online")[0] == 0 and not m.tried


def test_the_screen_says_what_helps():
    def text(problem, **w):
        return " ".join("".join(t for _, t in line).strip() for line in screen.render({"problem": problem, "wlan": w}, 80, 25))
    assert "USB network adapter" in text("cable", card=False, kept="", late=True)
    assert "USB network adapter" not in text("cable", card=False, kept="", late=False)
    assert "Wi-Fi “Zuhause”" in text("cable", card=True, kept="Zuhause", late=False) and "press the W key" in text("address", card=True, kept="Zuhause", late=False)
