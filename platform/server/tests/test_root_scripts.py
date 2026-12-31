"""What root does in folders that belong to the API's user (/var/lib/bcc, /srv/nas), and the care scripts."""
import importlib.machinery
import importlib.util
import json
import os
import re
import subprocess

import pytest

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
if not os.path.exists(os.path.join(ROOT, "helper", "bcc-priv")):
    pytest.skip("helper/ and deploy/ are not part of the sealed test copy", allow_module_level=True)


def text(name):
    with open(os.path.join(ROOT, "deploy", name), encoding="utf-8") as f:
        return f.read()


def bash(code, **env):
    return subprocess.run(["bash", "-c", code], capture_output=True, text=True, timeout=30, env={**os.environ, **env})


@pytest.fixture()
def m(tmp_path, monkeypatch):
    loader = importlib.machinery.SourceFileLoader("bcc_priv", os.path.join(ROOT, "helper", "bcc-priv"))
    mod = importlib.util.module_from_spec(importlib.util.spec_from_loader("bcc_priv", loader))
    loader.exec_module(mod)
    monkeypatch.setattr(mod, "nas_ids", lambda: (os.getuid(), os.getgid()))
    for k in ("USERS", "FAMILY", "TRASH", "BACKUPS"):
        (tmp_path / k).mkdir()
        monkeypatch.setattr(mod, k, str(tmp_path / k))
    return mod


def test_no_link_leads_root_to_another_folder(m, tmp_path):
    """An API taken over from outside could have had any folder of the server handed over (and with it the whole server)."""
    etc = tmp_path / "etc"
    etc.mkdir()
    etc.chmod(0o755)
    (tmp_path / "USERS" / "anna").symlink_to(etc)
    (tmp_path / "FAMILY" / "Laptop").symlink_to(etc)
    for call in (lambda: m.own_dir("anna"), lambda: m.device_dir("laptop"), lambda: m.fam_mount("anna")):
        with pytest.raises(SystemExit):
            call()
    assert etc.stat().st_mode & 0o7777 == 0o755 and os.listdir(etc) == []
    m.own_dir("ben")
    m.device_dir("familien-laptop")
    for d in ("USERS/ben", "TRASH/ben", "BACKUPS/ben", "FAMILY/Familien-Laptop"):
        assert (tmp_path / d).stat().st_mode & 0o7777 == 0o2770
    m.own_dir("ben")                                              # again: PIN change


@pytest.mark.parametrize("script", ["bcc-autooff", "bcc-autoreboot", "bcc-healthcheck", "bcc-container-update"])
def test_notes_for_the_verwaltung_follow_no_link(tmp_path, script):
    secret, state = tmp_path / "secret", tmp_path / "state.json"
    secret.write_text("geheim")
    secret.chmod(0o600)
    state.symlink_to(secret)
    code = text(script).replace("-o nas -g nas ", "").replace("chown nas:nas", "chmod 666")
    if "state() {" in code:
        part = re.search(r"^state\(\) \{.*\}$", code, re.M)[0] + '\nstate "Test"'
    elif script == "bcc-healthcheck":
        part = 'now=Test; old=; age=0\n' + code[code.index('if [ "$now" != "$old" ]'):].replace("/usr/local/sbin/bcc-notify", "true")
    else:
        part = "results=()\n" + code[code.index("printf '{\"time\": %s, \"services\""):]
    r = bash(part, STATE=str(state))
    assert r.returncode == 0, r.stderr
    assert secret.read_text() == "geheim" and secret.stat().st_mode & 0o777 == 0o600
    assert "Test" in state.read_text() or json.loads(state.read_text())["services"] == []


@pytest.mark.parametrize("script", ["bcc-autooff", "bcc-autoreboot"])
def test_transfers_are_noticed_on_every_server(tmp_path, script):
    """The name of the network card was fixed: on another machine nobody noticed an upload, and it was cut off by the night mode."""
    net = tmp_path / "net" / "eno1" / "statistics"
    net.mkdir(parents=True)
    (net / "tx_bytes").write_text("0\n")
    (net / "rx_bytes").write_text("1000\n")
    conf = tmp_path / "net.conf"
    conf.write_text("BCC_IFACE=eno1\nBCC_IP=10.0.0.5\n")
    code = text(script).replace("/sys/class/net", str(tmp_path / "net")).replace("/etc/bcc/net.conf", str(conf))
    busy = code[code.index("busy() {"):]
    busy = busy[:busy.index("\n}\n") + 3]
    head = "set -uo pipefail\nrunning() { return 1; }\nwho() { :; }\npgrep() { return 1; }\n"
    up = head + f"sleep() {{ echo 90000000 > {net}/rx_bytes; }}\n" + busy + "why=$(busy); echo \"[$why]\""
    assert bash(up).stdout.strip() == "[es werden gerade Dateien übertragen]"
    assert bash(head + "sleep() { :; }\n" + busy + "why=$(busy); echo \"[$why]\"").stdout.strip() == "[]"
    conf.write_text("BCC_IFACE=weg0\n")                          # no such card: no error, nothing to notice
    r = bash(head + "sleep() { :; }\n" + busy + "why=$(busy); echo \"[$why]\"")
    assert (r.stdout.strip(), r.stderr) == ("[]", "")


def test_tidying_up_keeps_the_builder_in_use(tmp_path):
    """Every week the Android builder was thrown away, too, and the next app had to make it again (a download of several GB)."""
    line = next(x for x in text("bcc-cleanup").splitlines() if "want=$(" in x)
    tag = re.search(r'^ANDROID_IMAGE = "(.*)"', text("bcc-dev"), re.M)[1]
    r = bash(line.replace("/usr/local/sbin/bcc-dev", os.path.join(ROOT, "deploy", "bcc-dev")) + f'\nprintf "%s\\n" "{tag}" bcc-android-builder:old | grep -vxF "$want"')
    assert r.stdout.split() == ["bcc-android-builder:old"]


def test_dns_filter_state_follows_no_link(tmp_path, monkeypatch):
    loader = importlib.machinery.SourceFileLoader("bcc_dns_filter", os.path.join(ROOT, "deploy", "bcc-dns-filter"))
    dns = importlib.util.module_from_spec(importlib.util.spec_from_loader("bcc_dns_filter", loader))
    loader.exec_module(dns)
    secret = tmp_path / "secret"
    secret.write_text("geheim")
    monkeypatch.setattr(dns, "STATUS", str(tmp_path / "dns.json"))
    (tmp_path / "dns.json.tmp").symlink_to(secret)
    dns._status(ok=True)
    dns._status(error="")
    assert secret.read_text() == "geheim" and not (tmp_path / "dns.json").is_symlink()
    assert json.loads((tmp_path / "dns.json").read_text())["ok"] is True
