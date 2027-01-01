"""Step scripts under supervision: answers, errors, and a step that hangs."""
import os
import socket
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import machine  # noqa: E402
import restore  # noqa: E402
import web  # noqa: E402


def make(tmp_path, script):
    m = machine.Machine.__new__(machine.Machine)
    m.folder, m.log_file, m.live, m.child, m.before_step = str(tmp_path), str(tmp_path / "log"), False, None, lambda step: None
    m.command = lambda step: ["bash", "-c", script]
    lines = []
    return m, lines, lambda: m.step("base", {"SETUP_KIND": "new"}, "", lines.append)


def test_answers_and_error(tmp_path):
    _, lines, go = make(tmp_path, "echo 'PROGRESS 5 los'; echo 'INFO gut'")
    assert go() is None and lines == ["PROGRESS 5 los", "INFO gut"]
    _, _, go = make(tmp_path, "echo 'ERROR Kabel'; exit 1")
    assert go() == "Kabel"


def test_waiting_for_the_network_is_not_stuck(tmp_path, monkeypatch):
    monkeypatch.setattr(machine, "QUIET", 1)
    monkeypatch.setattr(machine, "work_done", lambda: (0, 0.0))
    _, lines, go = make(tmp_path, "for i in $(seq 14); do echo 'WAIT Kein Internet'; sleep 0.5; done")
    assert go() is None and len(lines) == 14


def test_a_step_that_hangs_ends_with_a_sentence(tmp_path, monkeypatch):
    monkeypatch.setattr(machine, "QUIET", 1)
    monkeypatch.setattr(machine, "work_done", lambda: (0, 0.0))
    m, _, go = make(tmp_path, "echo 'PROGRESS 5 los'; sleep 300")
    begin = time.monotonic()
    assert "Nothing has moved" in go() and time.monotonic() - begin < 20
    assert m.child is None and "giving up" in open(m.log_file).read()


def test_work_counts_as_a_sign_of_life(monkeypatch):
    now = [0, 0.0]
    monkeypatch.setattr(machine, "work_done", lambda: tuple(now))
    w = machine.Watch(0)
    now[0] += 100_000
    assert not w.stuck()
    assert w.stuck()


def test_reads_the_real_counters():
    moved, busy = machine.work_done()
    assert moved > 0 and busy > 0


def test_the_door_on_port_80_never_opens_once_the_web_server_needs_it():
    def taken():
        with socket.socket() as s:
            return s.connect_ex(("127.0.0.1", port)) == 0
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    door = web.Door()
    door.open("127.0.0.1", "http://127.0.0.1/", port)
    assert taken()
    door.close()                                 # the network changed
    assert not taken()
    door.open("127.0.0.1", "http://127.0.0.1/", port)
    door.close(for_good=True)
    door.open("127.0.0.1", "http://127.0.0.1/", port)
    assert not taken()
    early = web.Door()                           # after a power cut the setup is quicker than the network
    early.close(for_good=True)
    early.open("127.0.0.1", "http://127.0.0.1/", port)
    assert not taken()


def test_files_that_are_broken_in_the_backup_are_named(tmp_path, monkeypatch):
    monkeypatch.setattr(restore, "log", lambda text: None)
    src = restore.Source.__new__(restore.Source)
    src.solid = lambda *args, **kw: (b"", [
        {"type": "log_message", "msgid": "BackupError", "message": "srv/nas/a: backup error"},                       # borg 1.4
        {"type": "log_message", "message": "srv/b: File has damaged (all-zero) chunks. Try running borg check --repair."},     # borg 1.2
        {"type": "log_message", "message": "Setting directory permissions  50%"}])
    assert src.extract("v", str(tmp_path)) == ["srv/nas/a", "srv/b"]
