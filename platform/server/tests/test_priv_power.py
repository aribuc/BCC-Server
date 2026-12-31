"""Switching off with a wake-up alarm: bcc-priv power-until (by hand) and the night mode. Without a sure alarm the server has to stay on."""
import datetime
import importlib.machinery
import importlib.util
import json
import os
import re
import subprocess
import time

import pytest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
SCRIPT = os.path.join(ROOT, "helper", "bcc-priv")


class Server:
    """What the helper calls: a clock chip, systemd and its jobs."""
    def __init__(self, tmp):
        self.alarm, self.state = tmp / "wakealarm", tmp / "state.json"
        self.alarm.write_text("")
        self.calls, self.jobs, self.off_by, self.alarm_works = [], set(), 0, True

    def run(self, cmd, **kw):
        self.calls.append(list(cmd))
        out = ""
        if cmd[0] == "rtcwake" and self.alarm_works:
            self.alarm.write_text(str(int(cmd[-1]) + self.off_by))
        if cmd[:2] == ["systemctl", "list-units"] and cmd[-1] in self.jobs:
            out = f"{cmd[-1]} loaded activating start"
        return subprocess.CompletedProcess(cmd, 0, stdout=out, stderr="")

    @property
    def switched_off(self):
        return any("poweroff" in c for c in self.calls)


@pytest.fixture()
def m(tmp_path, monkeypatch):
    if not os.path.exists(SCRIPT):
        pytest.skip("helper/ is not part of the sealed test copy (server/ only); runs in the full checkout")
    loader = importlib.machinery.SourceFileLoader("bcc_priv", SCRIPT)
    mod = importlib.util.module_from_spec(importlib.util.spec_from_loader("bcc_priv", loader))
    loader.exec_module(mod)
    mod.srv = Server(tmp_path)
    monkeypatch.setattr(mod, "WAKEALARM", str(mod.srv.alarm))
    monkeypatch.setattr(mod, "SCHEDULE_STATE", str(mod.srv.state))
    monkeypatch.setattr(mod, "nas_ids", lambda: (os.getuid(), os.getgid()))
    monkeypatch.setattr(mod.subprocess, "run", mod.srv.run)
    return mod


def test_sets_the_alarm_then_switches_off(m, capsys):
    wake = int(time.time()) + 8 * 3600
    m.cmd_power_until([str(wake)])
    assert json.loads(capsys.readouterr().out) == {"wake": wake}
    assert m.srv.alarm.read_text() == str(wake)
    names = [c[0] if c[0] != "systemctl" else " ".join(c[:2]) for c in m.srv.calls]
    assert names.index("rtcwake") < names.index("systemd-run") and m.srv.switched_off
    assert names.index("systemctl stop") < names.index("rtcwake")          # a night mode that is counting down does not change it
    assert json.loads(m.srv.state.read_text())["result"].startswith("von Hand ausgeschaltet, Wecker ")


def test_reminders_of_the_time_until_then_go_out_first(m):
    """After the alarm is sure, before it is switched off - and a push service that hangs does not keep the server on."""
    wake = int(time.time()) + 8 * 3600
    real = m.srv.run

    def run(cmd, **kw):
        if cmd[0].endswith("bcc-remind"):
            m.srv.calls.append(list(cmd))
            raise subprocess.TimeoutExpired(cmd, kw["timeout"])
        return real(cmd, **kw)
    m.subprocess.run = run
    m.cmd_power_until([str(wake)])
    order = [os.path.basename(c[0]) for c in m.srv.calls]
    assert order.index("rtcwake") < order.index("bcc-remind") < order.index("systemd-run") and m.srv.switched_off
    assert ["/usr/local/sbin/bcc-remind", str(wake)] in m.srv.calls
    m.srv.calls.clear()
    m.cmd_autooff_test([])
    order = [os.path.basename(c[0]) for c in m.srv.calls]
    assert order == ["rtcwake", "bcc-remind", "systemd-run"] and abs(int(m.srv.calls[1][1]) - time.time() - 180) < 5
    m.srv.calls.clear()
    m.cmd_power(["poweroff"])                    # nobody knows when it will be back
    assert "bcc-remind" not in str(m.srv.calls)


def test_night_mode_sends_the_reminders_last(tmp_path):
    path = os.path.join(ROOT, "deploy", "bcc-autooff")
    if not os.path.exists(path):
        pytest.skip("deploy/ is not part of the sealed test copy")
    code = open(path, encoding="utf-8").read()
    alarm, remind, off = (code.index(x) for x in ("if ! rtcwake", '/usr/local/sbin/bcc-remind "$wake" || true', "\nsystemctl poweroff"))
    assert alarm < remind < off


def test_script_that_sends_them(tmp_path):
    """bcc-remind: until ten minutes after the start; the key never shows up in the list of processes; never fails."""
    path = os.path.join(ROOT, "deploy", "bcc-remind")
    if not os.path.exists(path):
        pytest.skip("deploy/ is not part of the sealed test copy")
    (tmp_path / "curl").write_text(f'#!/bin/sh\necho "$@" > {tmp_path}/args\ncat > {tmp_path}/stdin\nexit 7\n')
    (tmp_path / "logger").write_text("#!/bin/sh\n")
    (tmp_path / "cat").write_text('#!/bin/sh\n[ "$1" = /etc/bcc/alerts-key ] && echo testkey || exec /usr/bin/cat "$@"\n')
    for f in ("curl", "logger", "cat"):
        (tmp_path / f).chmod(0o755)
    env = {**os.environ, "PATH": f"{tmp_path}:{os.environ['PATH']}"}
    assert subprocess.run(["bash", path, "1800000000"], env=env).returncode == 0
    args = (tmp_path / "args").read_text()
    assert '{"until": 1800000600}' in args and "/api/calendar/push/flush" in args and "--max-time 25" in args and "testkey" not in args
    assert (tmp_path / "stdin").read_text() == 'header = "X-BCC-Alert-Key: testkey"\n'
    for bad in ([], ["morgen"], ["1; reboot"]):
        assert subprocess.run(["bash", path, *bad], env=env, capture_output=True).returncode == 2


def test_clock_chip_a_second_off_is_fine(m):
    m.srv.off_by = -1
    m.cmd_power_until([str(int(time.time()) + 3600)])
    assert m.srv.switched_off


def test_stays_on_without_a_sure_alarm(m, capsys):
    m.srv.alarm_works = False
    with pytest.raises(SystemExit):
        m.cmd_power_until([str(int(time.time()) + 3600)])
    assert "bleibt der Server an" in capsys.readouterr().err and not m.srv.switched_off and not m.srv.state.exists()
    os.remove(m.srv.alarm)
    with pytest.raises(SystemExit):
        m.cmd_power_until([str(int(time.time()) + 3600)])
    assert "Weck-Zeitgeber" in capsys.readouterr().err and not m.srv.switched_off


@pytest.mark.parametrize("unit,name", [("bcc-backup.service", "Backup"), ("bcc-deploy@*.service", "Installation"), ("apt-daily-upgrade.service", "Update")])
def test_never_in_the_middle_of_a_job(m, capsys, unit, name):
    m.srv.jobs = {unit}
    with pytest.raises(SystemExit):
        m.cmd_power_until([str(int(time.time()) + 3600)])
    assert name in capsys.readouterr().err and not m.srv.switched_off and m.srv.alarm.read_text() == ""


@pytest.mark.parametrize("arg", ["", "07:00", "-1", "1; reboot", "10000000000", "+60", "60", "²²²²²²²²²²"])
def test_only_a_time_within_the_next_day(m, arg):
    for a in ([arg], [], [arg, arg]):
        with pytest.raises(SystemExit):
            m.cmd_power_until(a)
    for t in (time.time() - 5, time.time() + 60, time.time() + 26 * 3600):
        with pytest.raises(SystemExit):
            m.cmd_power_until([str(int(t))])
    assert m.srv.calls == []


@pytest.mark.parametrize("script", ["bcc-autooff", "bcc-autoreboot", "bcc-cleanup"])
def test_scripts_notice_running_jobs(script):
    """A running one-shot job is "activating": `is-active` says no and the server would be switched off during a backup."""
    path = os.path.join(ROOT, "deploy", script)
    if not os.path.exists(path):
        pytest.skip("deploy/ is not part of the sealed test copy")
    code = "\n".join(line for line in open(path, encoding="utf-8").read().splitlines() if not line.lstrip().startswith("#"))
    assert "is-active" not in code and "running bcc-backup.service" in code.replace('running "$u.service"', "running bcc-backup.service")


@pytest.mark.parametrize("now,on,wake", [
    ((2026, 12, 22, 23, 1), "06:00", (2026, 12, 23, 6, 0)),      # an ordinary night
    ((2026, 12, 20, 1, 31), "08:00", (2026, 12, 20, 8, 0)),      # switched off after midnight
    ((2027, 3, 27, 23, 1), "06:00", (2027, 3, 28, 6, 0)),        # clocks go forward at 02:00
    ((2027, 10, 30, 23, 1), "06:00", (2027, 10, 31, 6, 0)),      # clocks go back at 03:00
])
def test_night_mode_wakes_at_the_local_time(monkeypatch, capsys, now, on, wake):
    path = os.path.join(ROOT, "deploy", "bcc-autooff")
    if not os.path.exists(path):
        pytest.skip("deploy/ is not part of the sealed test copy")
    code = re.search(r"wake=\$\(python3 - \"\$ON\" <<'PY'\n(.*?)\nPY\n", open(path, encoding="utf-8").read(), re.S)[1]

    class Clock(datetime.datetime):
        @classmethod
        def now(cls, tz=None):
            return cls(*now)
    monkeypatch.setenv("TZ", "Europe/Berlin")
    time.tzset()
    try:
        monkeypatch.setattr(datetime, "datetime", Clock)
        monkeypatch.setattr("sys.argv", ["-", on])
        exec(code, {})
        assert time.localtime(int(capsys.readouterr().out))[:5] == wake
    finally:
        monkeypatch.undo()
        time.tzset()
