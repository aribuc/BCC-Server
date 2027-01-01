"""Signed updates from GitHub (deploy/bcc-dev): only a newer release with the right signature is offered, only that package is
installed, and the version from before comes back when the new one does not start."""
import hashlib
import json
import os
import shutil
import sqlite3
import subprocess
import tarfile

import pytest
from test_dev_links import dev  # noqa: F401  (the same script, with all its folders in tmp)

if not shutil.which("ssh-keygen"):
    pytest.skip("needs ssh-keygen", allow_module_level=True)
OLD, NEW = 1798000000, 1799000000


def key(folder, name):
    subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-C", "test", "-f", f"{folder}/{name}"], check=True)
    return f"{folder}/{name}"


def release(folder, version, script):
    """What install.sh does for real: put the release into place. The test version writes its name to "ran"."""
    os.makedirs(f"{folder}/deploy")
    with open(f"{folder}/deploy/release", "w") as f:
        f.write(f"{version} abc\n")
    with open(f"{folder}/deploy/install.sh", "w") as f:
        f.write(script)


@pytest.fixture
def hub(dev, tmp_path, monkeypatch):  # noqa: F811
    """A made-up GitHub: hub.put() publishes, fetch() reads from it."""
    m = dev
    web = tmp_path / "github"
    web.mkdir()
    m.releases, m.started, m.told, m.ran = [], [], [], tmp_path / "ran"
    signer = key(tmp_path, "owner")
    (tmp_path / "signers").write_text('bcc-update namespaces="bcc-update" ' + open(signer + ".pub").read())
    release(tmp_path / "src", OLD, f"echo old >> {m.ran}\n")
    db = sqlite3.connect(tmp_path / "bcc.db")
    db.execute("CREATE TABLE t (x)")
    db.close()
    for k, v in {"SIGNERS": "signers", "TEST_SERVER": "test-server", "INSTALLED": "src", "DB": "bcc.db"}.items():
        monkeypatch.setattr(m, k, str(tmp_path / v))
    monkeypatch.setattr(m, "run", subprocess.run)    # tar, ssh-keygen and install.sh for real
    monkeypatch.setattr(m, "start", m.started.append)
    monkeypatch.setattr(m, "notify", lambda prio, title, msg: m.told.append(title))

    def put(version=NEW, script="", signer=signer, prerelease=False, said=None, **change):
        d = web / f"server-{version}"
        release(d / "tree", version, script or f"echo new >> {m.ran}\n")
        with tarfile.open(d / "bcc-update.tar.gz", "w:gz") as t:
            t.add(d / "tree/deploy", "deploy")
        pack = (d / "bcc-update.tar.gz").read_bytes()
        (d / "bcc-update.json").write_text(json.dumps({"version": said or version, "sha": "a" * 40, "notes": "Neues",
                                                       "sha256": hashlib.sha256(pack).hexdigest(), "size": len(pack), **change}))
        subprocess.run(["ssh-keygen", "-q", "-Y", "sign", "-f", signer, "-n", "bcc-update", str(d / "bcc-update.json")], check=True)
        m.releases.append({"tag_name": f"server-{version}", "prerelease": prerelease})
        return d

    def fetch(url, dest, limit, seconds=30):
        assert url.startswith("https://")
        if "/releases?" in url:
            with open(dest, "w") as f:
                json.dump(m.releases, f)
        else:
            shutil.copy(web / url.split("/download/")[1], dest)
    monkeypatch.setattr(m, "fetch", fetch)
    m.put = put
    return m


def run(m, rid):
    m.cmd_approve([rid, "admin"])
    m.cmd_run([rid])
    return m.load(rid)


def test_offers_and_installs_a_newer_release(hub):
    hub.releases.append({"tag_name": "kalender-1.2", "prerelease": False})
    hub.cmd_update_check([])
    assert hub.requests() == []                     # no release of the server yet
    hub.put(OLD)
    hub.cmd_update_check([])
    assert hub.requests() == []                     # that one runs already
    hub.put()
    hub.cmd_update_check([])
    hub.cmd_update_check(["--again"])
    [r] = hub.requests()                            # offered once, nothing happens by itself
    assert (r["status"], r["version"], r["notes"], hub.told, hub.started) == ("waiting", NEW, "Neues", ["BCC: update available"], [])
    r = run(hub, r["id"])
    assert (r["status"], hub.ran.read_text()) == ("done", "new\n")
    assert os.listdir(hub.WORK) == []
    assert os.stat(f"{hub.BASE}/before-update.db").st_mode & 0o77 == 0


def test_newest_release_replaces_a_waiting_one_and_a_refused_one_stays_away(hub):
    hub.put()
    hub.cmd_update_check([])
    hub.put(NEW + 5)
    hub.cmd_update_check([])
    a, b = sorted(hub.requests(), key=lambda r: r["version"])
    assert (a["status"], b["status"]) == ("cancelled", "waiting")
    hub.cmd_reject([b["id"], "admin"])
    hub.cmd_update_check([])
    assert not [r for r in hub.requests() if r["status"] == "waiting"]
    hub.cmd_update_check(["--again"])               # the button in the Verwaltung
    assert [r["version"] for r in hub.requests() if r["status"] == "waiting"] == [NEW + 5]


def test_releases_on_trial_are_only_for_test_servers(hub):
    hub.put(prerelease=True)
    hub.cmd_update_check([])
    assert hub.requests() == []
    open(hub.TEST_SERVER, "w").close()
    hub.cmd_update_check([])
    assert len(hub.requests()) == 1


@pytest.mark.parametrize("wrong", ["foreign key", "changed", "old one under a new name"])
def test_nothing_is_offered_without_the_right_signature(hub, tmp_path, wrong):
    if wrong == "foreign key":
        hub.put(signer=key(tmp_path, "stranger"))
    elif wrong == "changed":
        f = hub.put() / "bcc-update.json"
        f.write_text(f.read_text().replace("Neues", "Böses"))
    else:
        hub.put(said=NEW - 5)
    with pytest.raises(SystemExit):
        hub.cmd_update_check(["--again"])
    hub.cmd_update_check([])                        # at night it only goes into the log
    assert hub.requests() == []


def test_another_package_than_the_signed_one_is_not_installed(hub):
    d = hub.put()
    hub.cmd_update_check([])
    [r] = hub.requests()
    with open(d / "bcc-update.tar.gz", "ab") as f:
        f.write(b"x")
    r = run(hub, r["id"])
    assert (r["status"], hub.ran.exists(), os.listdir(hub.WORK)) == ("failed", False, [])


def test_version_from_before_comes_back(hub):
    hub.put(script=f"echo broken >> {hub.ran}\nexit 1\n")
    hub.cmd_update_check([])
    [r] = hub.requests()
    r = run(hub, r["id"])
    assert (r["status"], hub.ran.read_text()) == ("failed", "broken\nold\n") and "version from before" in r["result"]
    hub.cmd_update_check([])
    assert len(hub.requests()) == 1                 # not offered again every night


def test_goes_on_after_a_power_cut(hub):
    hub.put()
    hub.cmd_update_check([])
    [r] = hub.requests()
    if not (pid := os.fork()):
        real = hub.Job.sh
        hub.Job.sh = lambda job, cmd, **kw: os._exit(9) if cmd[0] == "bash" else real(job, cmd, **kw)
        run(hub, r["id"])
        os._exit(0)
    assert os.waitstatus_to_exitcode(os.waitpid(pid, 0)[1]) == 9
    assert hub.load(r["id"])["status"] == "running"
    hub.cmd_update_check([])                        # at the next start
    assert hub.started == [r["id"]]
    hub.cmd_run([r["id"]])
    assert (hub.load(r["id"])["status"], hub.ran.read_text(), os.listdir(hub.WORK)) == ("done", "new\n", [])
