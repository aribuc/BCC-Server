"""The setup wizard: web page in the home network, engine behind it, picture on the server's screen. See README.md.

Started by bcc-setup.service as root. For trying the page on a developer's computer (never as root, nothing is touched):
  BCC_SETUP_PRETEND=two-disks python3 deploy/setup/wizard.py --port 8540 --state /some/folder
"""
import argparse
import ipaddress
import os
import signal
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.dont_write_bytecode = True

import channel  # noqa: E402
import machine  # noqa: E402
import web  # noqa: E402
from engine import Engine  # noqa: E402

IDLE = 3600                                               # own Debian: nobody came for an hour -> stop again
CLOSED = 600                                              # something was changed and the page was just closed -> tidy up without "Done"


def the_machine(folder: str):
    scene = os.environ.get("BCC_SETUP_PRETEND")
    if not scene:
        if os.geteuid() != 0:
            sys.exit("Please start as root: sudo bash deploy/setup.sh")
        return machine.Machine(folder)
    if os.geteuid() == 0:                                 # pretending is for developers, a real server never gets here
        sys.exit("BCC_SETUP_PRETEND does not work as root.")
    sys.path.insert(0, os.path.join(HERE, "tests"))
    import pretend  # noqa: PLC0415
    return pretend.Machine(folder, scene)


def main() -> None:
    a = argparse.ArgumentParser()
    a.add_argument("--port", type=int, default=machine.PORT)
    a.add_argument("--state", default="/var/lib/bcc-setup")
    a = a.parse_args()
    os.umask(0o077)
    m = the_machine(a.state)
    engine = Engine(m, a.state)
    site = web.Site(engine)
    server, door = None, web.Door()
    here: dict = {}

    def close_door(step: str) -> None:                    # port 80 belongs to the real web server from here on
        if step == "install":
            door.close(for_good=True)
    m.before_step = close_door
    if "install" in engine.s["done"]:                     # started again after that
        door.close(for_good=True)

    def bye(*_):
        m.stop()
        os._exit(0)
    signal.signal(signal.SIGTERM, bye)
    signal.signal(signal.SIGINT, bye)
    engine.begin()
    shown, checked, trouble = None, 0.0, ""
    while True:
        if time.monotonic() - checked > 3 or not server:
            checked = time.monotonic()
            net = m.network()
            if net != here or (net.get("ip") and not server):
                door.close()
                if server:
                    server.shutdown()
                    server.server_close()
                server = None
                here = net
                if net.get("ip"):
                    site.lan = ipaddress.ip_network(net["lan"])
                    try:
                        server = web.serve(site, net["ip"], a.port)
                        m.log(f"address {net['ip']} in {net['lan']} on {net['iface']}")
                    except OSError as e:                  # tried again every second
                        here = {}
                        if str(e) != trouble:
                            trouble = str(e)
                            m.log(f"{net['ip']} port {a.port}: {e}")
                    if server and not m.pretending:
                        m.open_firewall(net["lan"])
                        door.open(net["ip"], f"http://{net['ip']}:{a.port}/")
        v = engine.view()
        view = {"stage": v["stage"], "run": v.get("run"), "problem": here.get("problem")}
        if server:
            address = f"http://{here['ip']}:{a.port}"
            view.update(address=address, url=f"{address}/#{site.channel.code}", pretty=channel.pretty(site.channel.code))
        if view != shown:
            m.show(view)
            shown = view
        if engine.s["mode"] != "stick" and v["stage"] == "ask" and time.time() - engine.contact > IDLE:
            m.log("nobody came - the wizard stops, nothing was changed")
            m.leave()
            time.sleep(60)
        if engine.s["mode"] == "change" and v["stage"] == "finish" and time.time() - engine.contact > CLOSED:
            engine.done()
        time.sleep(1)


if __name__ == "__main__":
    main()
