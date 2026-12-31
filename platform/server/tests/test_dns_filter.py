"""bcc-dns-filter: builds the dnsmasq block list from the HaGeZi lists (only via the BCC VPN)."""
import importlib.machinery
import importlib.util
import os

import pytest

SCRIPT = os.path.join(os.path.dirname(__file__), "..", "..", "deploy", "bcc-dns-filter")


@pytest.fixture(scope="module")
def m():
    if not os.path.exists(SCRIPT):
        pytest.skip("deploy/ is not part of the sealed test copy (server/ only); runs in the full checkout")
    loader = importlib.machinery.SourceFileLoader("bcc_dns_filter", SCRIPT)
    spec = importlib.util.spec_from_loader("bcc_dns_filter", loader)
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


def test_parse_keeps_only_clean_domains(m):
    text = "# HaGeZi\n\nAds.Example.com\nbad domain.com\nserver=/x/1.2.3.4\nlocal=/y/\n-x.com\n" \
           "ok-1.tracker.net\n*.wild.com\n1.2.3.4\nlocalhost\ntrail.com.\n"
    assert m.parse_list(text) == {"ads.example.com", "ok-1.tracker.net", "trail.com"}


def test_conf_blocks_and_allows(m):
    conf = m.build_conf({"ads.example.com", "account.xiaomi.com", "x.play.google.com", "xiaomi.com"})
    lines = conf.splitlines()
    assert "local=/ads.example.com/" in lines
    assert "local=/xiaomi.com/" in lines
    # allowed domains and their subdomains are never blocked, and win against a blocked parent
    assert "local=/account.xiaomi.com/" not in lines
    assert "local=/x.play.google.com/" not in lines
    assert "server=/account.xiaomi.com/#" in lines
    assert "server=/play.google.com/#" in lines


def test_xiaomi_ads_always_blocked(m):
    lines = m.build_conf(set()).splitlines()
    for d in ("api.ad.xiaomi.com", "data.mistat.xiaomi.com", "tracking.intl.miui.com", "ad.mi.com"):
        assert f"local=/{d}/" in lines


def test_must_keep_working(m):
    for d in ("account.xiaomi.com", "update.miui.com", "i.mi.com", "play.google.com", "play.googleapis.com",
              "android.clients.google.com", "mtalk.google.com"):
        assert m.allowed(d)
        assert m.allowed("sub." + d)
    assert not m.allowed("api.ad.xiaomi.com")
    assert not m.allowed("evilplay.google.com.ads.net")


def test_conf_has_only_safe_lines(m):
    conf = m.build_conf(m.parse_list("a.com\nb.org\n"))
    for line in conf.splitlines():
        assert line == "" or line.startswith("#") or line.startswith(("local=/", "server=/"))


def test_too_small_list_is_refused(m):
    with pytest.raises(ValueError):
        m.check_size({"a.com"}, minimum=1000)
    m.check_size({f"d{i}.com" for i in range(1000)}, minimum=1000)


def test_restart_failure_restores_old_list(m, tmp_path, monkeypatch):
    out = tmp_path / "bcc-block.conf"
    out.write_text("local=/old.com/\n")
    monkeypatch.setattr(m, "OUT", str(out))
    monkeypatch.setattr(m, "STATUS", str(tmp_path / "st.json"))
    monkeypatch.setattr(m, "LISTS", [("x", "u", 1)])
    monkeypatch.setattr(m, "fetch", lambda url: "new.com\n")
    calls = []

    class R:
        def __init__(self, rc):
            self.returncode, self.stdout, self.stderr = rc, "", "bind failed"

    def run(cmd, **kw):
        calls.append(cmd)
        if cmd[:2] == ["systemctl", "restart"]:
            return R(1 if len([c for c in calls if c[:2] == ["systemctl", "restart"]]) == 1 else 0)
        return R(0)
    monkeypatch.setattr(m.subprocess, "run", run)
    assert m.main() == 1
    assert out.read_text() == "local=/old.com/\n"
    assert [c for c in calls if c[:2] == ["systemctl", "restart"]] == [["systemctl", "restart", "dnsmasq"]] * 2
    assert ["systemctl", "reset-failed", "dnsmasq"] in calls


def test_restart_failure_without_old_list_removes_it(m, tmp_path, monkeypatch):
    out = tmp_path / "bcc-block.conf"
    monkeypatch.setattr(m, "OUT", str(out))
    monkeypatch.setattr(m, "STATUS", str(tmp_path / "st.json"))
    monkeypatch.setattr(m, "LISTS", [("x", "u", 1)])
    monkeypatch.setattr(m, "fetch", lambda url: "new.com\n")

    class R:
        returncode, stdout, stderr = 1, "", ""
    monkeypatch.setattr(m.subprocess, "run", lambda cmd, **kw: R() if cmd[:2] == ["systemctl", "restart"] else type("Ok", (), {"returncode": 0, "stdout": "", "stderr": ""})())
    assert m.main() == 1
    assert not out.exists()
