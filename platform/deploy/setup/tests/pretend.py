"""A made-up computer for trying the whole setup without one: nothing outside the state folder is touched. Only for developers.

  BCC_SETUP_PRETEND=<scene> [BCC_SETUP_PRETEND_ERROR=<step>] [BCC_SETUP_PRETEND_SPEED=20] python3 deploy/setup/wizard.py --port 8540 --state DIR

Scenes are at the end of this file. ERROR = this step fails at its first try. SPEED = so many times faster than real.
DIR/plug and DIR/unplug: file with the name of a disk (see DISKS) = it is plugged in or pulled out. DIR/network: "cable" or "address".
"""
import json
import os
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import disks as dk  # noqa: E402
import machine  # noqa: E402

GB = dk.GB
KEY = "AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GGGG-HHHH"
NASKEY = "ABCDE-FGHIJ-KLMNO-PQRST-UVWXY-Z2345-67ABC-DEFGH"


def part(name, fs=None, label=None, size=100 * GB, type_="", **more):
    return {"name": name, "kname": name, "path": f"/dev/{name}", "type": "part", "size": size, "fstype": fs, "label": label, "parttypename": type_, "mountpoints": [], **more}


def disk(dev, link, model, size, tran, rota=False, children=(), **more):
    return {"name": dev, "kname": dev, "path": f"/dev/{dev}", "type": "disk", "size": size, "model": model, "serial": link.rsplit("_", 1)[-1], "tran": tran,
            "rota": rota, "rm": False, "ro": False, "children": list(children), "mountpoints": [], "link": f"{dk.BYID}{link}", **more}


WINDOWS = lambda d: [part(f"{d}1", "vfat", "SYSTEM", type_="EFI System"), part(f"{d}2", None, type_="Microsoft reserved"), part(f"{d}3", "ntfs", "Windows")]  # noqa: E731
DISKS = {
    "ssd": disk("nvme0n1", "nvme-Samsung_SSD_980_500GB_S64DNX0R1", "Samsung SSD 980 500GB", 500107862016, "nvme"),
    "ssd-windows": disk("nvme0n1", "nvme-WD_Blue_SN570_1TB_22123A8", "WD Blue SN570 1TB", 1000204886016, "nvme", children=WINDOWS("nvme0n1p")),
    "ssd-small": disk("sda", "ata-KINGSTON_SA400S37240G_50026B7", "KINGSTON SA400S37240G", 240057409536, "sata", children=WINDOWS("sda")),
    "hdd": disk("sdb", "ata-WDC_WD40EFRX-68N32N0_WD-WCC7K1", "WDC WD40EFRX-68N32N0", 4000787030016, "sata", True),
    "hdd-files": disk("sdb", "ata-ST2000DM008-2FR102_ZFL1A2B3", "ST2000DM008-2FR102", 2000398934016, "sata", True, [part("sdb1", "ntfs", "Fotos alt")]),
    "hdd-same": disk("sdc", "ata-TOSHIBA_HDWD110_78UTK1NS", "TOSHIBA HDWD110", 1000204886016, "sata", True),
    "hdd-same2": disk("sdf", "ata-TOSHIBA_HDWD110_91XTK7FS", "TOSHIBA HDWD110", 1000204886016, "sata", True),
    "usb": disk("sdc", "usb-WD_Elements_25A2_575842314139-0:0", "Elements 25A2", 2000365289472, "usb", True, [part("sdc1", "exfat", "Elements")], vendor="WD", serial="575842314139"),
    "old-plain": disk("sdd", "ata-Samsung_SSD_870_QVO_2TB_S5RP1", "Samsung SSD 870 QVO 2TB", 2000398934016, "sata", False, [part("sdd1", "LVM2_member")]),
    "old-locked": disk("sdd", "ata-CT2000MX500SSD1_2211E61", "CT2000MX500SSD1", 2000398934016, "sata", False,
                       [part("sdd1", "LVM2_member", children=[part("nas--vg-nas", "crypto_LUKS", "bcc-nas", type="lvm")])]),
    "backup": disk("sde", "ata-ST1000LM035-1RK172_WL1X9ABC", "ST1000LM035-1RK172", 1000204886016, "sata", True, [part("sde1", "LVM2_member")]),
    "tiny": disk("sda", "ata-SATADOM_16GB_A1B2C3", "SATADOM 16GB", 16013942784, "sata"),
    "stick": disk("sdz", "usb-Intenso_Rainbow_Line_9207123-0:0", "Rainbow Line", 31457280000, "usb", False, [part("sdz1", "iso9660", "BCC-SERVER")], vendor="Intenso", rm=True),
    "own-system": disk("sda", "ata-INTEL_SSDSC2KW256G8_BTLA1", "INTEL SSDSC2KW256G8", 256060514304, "sata", False, [part("sda1", "ext4", mountpoints=["/"])]),
    "nas-running": disk("sdb", "ata-WDC_WD20EARX-00P_WD-WCAZA1", "WDC WD20EARX-00PASB0", 2000398934016, "sata", True, [part("sdb1", "crypto_LUKS", "bcc-nas", mountpoints=["/srv/nas"])]),
}
VGS = {"/dev/sdd1": "nas-vg", "/dev/sde1": "backup-vg"}
SCENES = {  # disks beside the stick, mode
    "none": ([], "stick"), "tiny": (["tiny"], "stick"),
    "bios-one": (["ssd"], "stick"), "bios-two": (["ssd", "hdd-same"], "stick"),          # started without UEFI
    "one": (["ssd"], "stick"), "one-windows": (["ssd-windows"], "stick"),
    "two": (["ssd-small", "hdd"], "stick"), "two-same": (["ssd-windows", "hdd-same"], "stick"),
    "raid": (["ssd-small", "hdd-same", "hdd-same2"], "stick"),
    "three": (["ssd-small", "hdd-files", "usb"], "stick"),
    "kept": (["ssd-small", "old-plain", "hdd"], "stick"), "kept-locked": (["ssd-small", "old-locked"], "stick"),
    "restore": (["ssd-small", "hdd", "backup"], "stick"), "restore-one": (["ssd", "backup"], "stick"), "restore-kept": (["ssd-small", "old-locked", "backup"], "stick"),
    "own": (["own-system", "hdd-files", "usb"], "own"), "own-alone": (["own-system"], "own"),
    "change": (["own-system", "nas-running", "usb"], "change"), "change-raid": (["own-system", "nas-running", "usb", "hdd-same2"], "change"),
}


class Machine(machine.Machine):
    pretending = True

    def __init__(self, folder: str, scene: str):
        os.makedirs(folder, mode=0o700, exist_ok=True)
        self.folder, self.child, self.before_step = folder, None, lambda step: None
        self.log_file, self.run_folder = f"{folder}/log.txt", folder
        self.names, self.kind = SCENES[scene]
        self.bios = scene.startswith("bios")
        self.failed: set[str] = set()
        self.speed = float(os.environ.get("BCC_SETUP_PRETEND_SPEED", "20"))
        self.live = self.kind == "stick" and not os.path.exists(f"{folder}/installed")
        if self.kind == "stick":
            self.names = ["stick", *self.names]

    def _read(self, name):
        try:
            return open(f"{self.folder}/{name}").read().split()
        except OSError:
            return []

    def mode(self):
        return self.kind

    def network(self):
        p = self._read("network")
        return {"problem": p[0]} if p and p[0] in ("cable", "address") else {"ip": p[0] if p else "127.0.0.1", "lan": "127.0.0.0/8", "iface": "lo"}

    def disks(self):
        time.sleep(1)
        names = [n for n in self.names + self._read("plug") if n not in self._read("unplug")]
        tree = json.loads(json.dumps([DISKS[n] for n in names]))
        if os.path.exists(f"{self.folder}/installed"):
            plan = json.load(open(f"{self.folder}/state.json"))["plan"]
            for d in tree:
                if plan and d["link"] == plan["system"]["id"]:
                    d["children"] = [part(d["kname"] + "1", "ext4", "bcc-system", mountpoints=["/"]), part(d["kname"] + "2", None, None, partlabel="bcc-daten")]
        links = {d["kname"]: [d["link"]] for d in tree}
        return dk.build(tree, VGS, links, lambda x: next(k for k, v in links.items() if x in v), self.bios)

    def release(self, env):
        pass

    def websites(self):
        return self.kind != "own"

    def current(self):
        return {"parts": {"samba": True, "vaultwarden": True, "homeassistant": False, "night": True}, "backup": False, "raid": {"missing": 1, "need": 1990 * GB} if "hdd-same2" in self.names else None}

    def sources(self):
        d = DISKS["backup"]
        return [{"id": "8c1d", "disk": d["link"], "encrypted_nas": True}] if "backup" in self.names and "backup" not in self._read("unplug") else []

    def same_disk(self, d, source):
        return False

    def check_backup(self, source, key):
        time.sleep(1.5)
        if machine.tidy_key(key, 4, 32) != KEY:
            return {"ok": False, "error": "This key does not fit the backup. Have another close look: it has 8 groups of 4 characters."}
        night = int(time.time()) // 86400 * 86400 + 3 * 3600
        return {"ok": True, "versions": [{"name": f"bcc-{i}", "time": time.strftime("%Y-%m-%dT%H:%M:%S+01:00", time.localtime(night - n * 86400)), "size": 412 * GB - n * GB, "needed": 440 * GB}
                                         for i, n in enumerate((0, 1, 2, 3, 7, 14, 30, 61, 400))], "server": {"name": "bcc-server", "persons": ["anna", "ben"]}}

    def check_nas_key(self, disk, key):
        time.sleep(0.5)
        return machine.tidy_key(key, 5, 40) == NASKEY

    def command(self, step):
        fail = step == os.environ.get("BCC_SETUP_PRETEND_ERROR") and not os.path.exists(f"{self.folder}/failed-{step}")
        if fail:
            open(f"{self.folder}/failed-{step}", "w").close()
        return ["bash", f"{HERE}/fake-step.sh", step, str(self.speed), "fail" if fail else "ok"]

    def reboot(self):
        """Goes down after a moment like the real one and comes back as the installed system."""
        def later():
            time.sleep(2)
            open(f"{self.folder}/installed", "w").close()
            os.execv(sys.executable, [sys.executable, "-c", f"import os, sys, time; time.sleep({max(1.0, 60 / self.speed)}); os.execv(sys.executable, [sys.executable, *{sys.argv!r}])"])
        threading.Thread(target=later, daemon=True).start()

    def sheet(self, plan):
        return {"ip": "192.168.0.17", "date": time.strftime("%d %b %Y"), "name": plan["name"], "kind": plan["kind"], "sysuser": machine.SYSUSER, "syspw": "" if plan["kind"] == "change" else "k7mwq2hx9tfd4npb",
                "adminpw": "t4kn-w8rb-hq2m-x7dc" if plan["kind"] == "new" else "",
                "code": "Y0HF-PZ1V-WJ9V-XVYB", "backupkey": "K3QM-V7YB-2PXR-N5TA-WQ4H-6DZC-MJ2F-R7LE", "backup": bool(plan["backup"]), "parts": plan["parts"], "own": plan["mode"] == "own",
                "naskey": "MZXW6-YTBOI-3Q2LO-VK5TG-HNR4E-ADWCP-7JYFS-X6QBU", "qr": machine.qr_svg("http://192.168.0.17/"),
                "appqr": machine.qr_svg("bccserver:192.168.0.17/Y0HF-PZ1V-WJ9V-XVYB")}

    def clean_up(self, plan):
        self.log(f"clean-up {plan['kind']}")

        def later():
            time.sleep(6)
            os._exit(0)
        threading.Thread(target=later, daemon=True).start()
