"""The step that loads the programs, with made-up docker and curl: nothing outside tmp_path is touched."""
import os
import shutil
import subprocess
import sys

DEPLOY = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def test_without_internet_the_programs_wait_and_go_on(tmp_path):
    shutil.copytree(DEPLOY, tmp_path / "payload/deploy", ignore=shutil.ignore_patterns("stick", "tests"))
    steps, net, tools = tmp_path / "payload/deploy/setup/steps", tmp_path / "net", tmp_path / "bin"
    lib = (steps / "lib.sh").read_text()
    assert "CADDY=/srv/stacks/caddy" in lib
    (steps / "lib.sh").write_text(lib.replace("CADDY=/srv/stacks/caddy", f"CADDY={tmp_path}/caddy"))
    (tmp_path / "net.conf").write_text("BCC_IP=10.0.0.2\nBCC_LAN=10.0.0.0/24\n")
    (tmp_path / "state").mkdir()
    tools.mkdir()
    for name, text in {"docker": f'case $1 in pull) [ -e {net} ] ;; image) exit 1 ;; esac', "curl": f"[ -e {net} ]",
                       "ip": "echo '2: lan inet 10.0.0.2/24'", "sleep": "exec /bin/sleep 0.02"}.items():
        (tools / name).write_text(f"#!/bin/bash\n{text}\n")
        (tools / name).chmod(0o755)
    env = {"PATH": f"{tools}:{os.environ['PATH']}", "SETUP_STATE": f"{tmp_path}/state", "BCC_NET_FILE": f"{tmp_path}/net.conf"}
    p = subprocess.Popen(["bash", steps / "containers.sh"], env=env, stdout=subprocess.PIPE, stderr=sys.stderr, text=True)
    lines = []
    for line in p.stdout:
        lines.append(line.strip())
        if line.startswith("WAIT "):
            net.touch()
    assert p.wait() == 0 and not any(x.startswith("ERROR") for x in lines), lines
    assert any(x.startswith("WAIT Kein Internet") for x in lines) and lines[-1] == "PROGRESS 100 Alle Programme sind da.", lines
