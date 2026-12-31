"""bcc-dev logs: the chat may read the kernel log (USB/disk errors), read-only, nothing else new."""
import importlib.machinery
import importlib.util
import os

import pytest

HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(HERE, "..", "..", "deploy", "bcc-dev")


@pytest.fixture
def dev(monkeypatch):
    if not os.path.exists(SCRIPT):
        pytest.skip("deploy/ is not part of the sealed test copy (server/ only); runs in the full checkout")
    loader = importlib.machinery.SourceFileLoader("bcc_dev", SCRIPT)
    spec = importlib.util.spec_from_loader("bcc_dev", loader)
    m = importlib.util.module_from_spec(spec)
    loader.exec_module(m)
    calls = []

    class R:
        stdout = "log"
        stderr = ""

    monkeypatch.setattr(m, "run", lambda args, **kw: calls.append(args) or R())
    m.calls = calls
    return m


def test_kernel_log_reads_kernel_messages_of_all_boots(dev, capsys):
    dev.cmd_logs(["kernel", "50"])
    assert dev.calls == [["journalctl", "_TRANSPORT=kernel", "-n", "50", "--no-pager", "-o", "short-iso"]]


def test_new_heal_and_reboot_units_are_readable(dev):
    for unit in ("bcc-nas-heal", "bcc-autoreboot", "bcc-cleanup"):
        dev.cmd_logs([unit, "10"])
    assert [c[2] for c in dev.calls] == ["bcc-nas-heal", "bcc-autoreboot", "bcc-cleanup"]


def test_unknown_unit_still_refused(dev):
    with pytest.raises(SystemExit):
        dev.cmd_logs(["ssh", "10"])


def test_status_backup_line_uses_the_result_the_backup_writes(dev):
    line = dev.backup_line({"result": "ok", "message": "Gesichert.", "last_ok": 0})
    assert line.startswith("Backup: ok – Gesichert. (zuletzt ok: ")
    assert "None" not in dev.backup_line({"message": "x"})


def test_disk_sorts_du_sizes_by_real_bytes(dev):
    assert dev._bytes("1.5G") > dev._bytes("900M") > dev._bytes("12K") > dev._bytes("0")
    assert dev._bytes("kaputt") == 0.0


def test_a_release_cut_off_by_a_power_failure_does_not_run_forever(dev, monkeypatch, tmp_path):
    monkeypatch.setattr(dev, "REQ", str(tmp_path))
    monkeypatch.setattr(dev.shutil, "chown", lambda *a, **kw: None)
    for rid, status in (("20261201-100000-aaaa", "running"), ("20261202-100000-bbbb", "running"), ("20261203-100000-cccc", "done")):
        dev.save({"id": rid, "status": status})
    dev.end_interrupted("20261202-100000-bbbb")
    assert [dev.load(r)["status"] for r in ("20261201-100000-aaaa", "20261202-100000-bbbb", "20261203-100000-cccc")] == ["failed", "running", "done"]
