"""A computer to try the installation stick on: QEMU with real disks (SATA, NVMe, USB), an old BIOS or UEFI with Secure Boot, a wired
network card in a network with DHCP (net.sh), a screen that can be photographed and a channel to run commands inside.

Nothing for the tests is built into the image: the machine hands a small service to systemd from outside (credentials in SMBIOS
strings, see systemd-debug-generator(8)). That works in the live system and in the installed one, and never on a real computer.
"""
import base64
import json
import os
import re
import shutil
import socket
import subprocess
import threading
import time
import uuid

OVMF = [("/usr/share/OVMF/OVMF_CODE_4M.fd", "/usr/share/OVMF/OVMF_VARS_4M.fd"),                       # Debian, Ubuntu
        ("/usr/share/edk2/x64/OVMF_CODE.4m.fd", "/usr/share/edk2/x64/OVMF_VARS.4m.fd")]               # Arch
OVMF_SECURE = [("/usr/share/OVMF/OVMF_CODE_4M.ms.fd", "/usr/share/OVMF/OVMF_VARS_4M.ms.fd"),
               ("/usr/share/OVMF/OVMF_CODE_4M.secboot.fd", "/usr/share/OVMF/OVMF_VARS_4M.ms.fd")]     # Microsoft's keys, switched on

PORT = "bcc.test"
SERVICE = r"""[Unit]
Description=Test channel of the virtual machine
DefaultDependencies=no
After=systemd-remount-fs.service systemd-tmpfiles-setup-dev.service
Conflicts=shutdown.target
Before=shutdown.target
[Service]
Environment=HOME=/root LC_ALL=C.UTF-8 PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin
ExecStart=/bin/bash -c 'until [ -e /dev/virtio-ports/""" + PORT + r""" ]; do sleep 0.2; done; exec 3<>/dev/virtio-ports/""" + PORT + r"""; echo READY >&3; while read -r -u 3 id cmd; do out=$$(base64 -d <<<"$$cmd" | /bin/bash 2>&1 3>&-; exit $${PIPESTATUS[1]}); code=$$?; echo "$$id $$code $$(base64 -w0 <<<"$$out")" >&3; done'
Restart=always
RestartSec=1
KillMode=process
[Install]
WantedBy=sysinit.target
"""


class Stuck(Exception):
    """The machine did not do what was expected in time."""


def disk(path: str, gb: float) -> str:
    """A new, empty disk file (sparse: it only takes the space that is really written)."""
    with open(path, "wb") as f:
        f.truncate(int(gb * 1_000_000_000) // 1_048_576 * 1_048_576)
    return path


class VM:
    """disks: [{"file", "bus": sata|nvme|usb|virtio, "serial"}], in this order. firmware: bios | uefi | secure."""

    def __init__(self, name: str, folder: str, firmware: str, disks: list[dict], stick: str | None = None, nic: str = "e1000e",
                 mac: str = "52:54:00:bc:c0:01", tap: str | None = None, ram: int = 3072, cpus: int = 2, extra: list[str] = ()):
        self.name, self.folder, self.firmware, self.disks, self.stick = name, os.path.abspath(folder), firmware, disks, stick
        self.nic, self.mac, self.tap, self.ram, self.cpus, self.extra = nic, mac, tap, ram, cpus, list(extra)
        self.screen = ["-vga", "std"]                # or for example ["-vga", "virtio"]
        self.vars = os.path.join(self.folder, f"{name}-{firmware}-vars.fd")
        self.pictures = os.path.join(self.folder, "bilder")
        os.makedirs(self.pictures, exist_ok=True)
        self.proc = self._qmp = self._port = None
        self.ready = self._id = self._shots = 0
        self._answers: dict[str, tuple[int, str]] = {}
        self._news = threading.Condition()
        self.sock = f"/tmp/bcc-vm-{os.getpid()}-{name}"

    # ------------------------------------------------------------ power
    def command(self) -> list[str]:
        c = ["qemu-system-x86_64", "-name", self.name, "-accel", "kvm", "-cpu", "host", "-smp", str(self.cpus), "-m", str(self.ram),
             "-machine", "q35" + (",smm=on" if self.firmware == "secure" else ""), "-display", "none", *self.screen,
             "-rtc", "base=utc", "-uuid", str(uuid.uuid5(uuid.NAMESPACE_DNS, self.name)), "-qmp", f"unix:{self.sock}.qmp,server=on,wait=off",
             "-chardev", f"socket,id=ch,path={self.sock}.port,server=on,wait=off", "-device", "virtio-serial-pci",
             "-device", f"virtserialport,chardev=ch,name={PORT}", "-device", "qemu-xhci,id=usb", "-device", "usb-kbd,bus=usb.0",
             "-smbios", "type=11,value=io.systemd.credential.binary:systemd.extra-unit.bcc-test.service=" + base64.b64encode(SERVICE.encode()).decode(),
             "-smbios", "type=11,value=io.systemd.credential:systemd.unit-dropin.sysinit.target=[Unit]\nWants=bcc-test.service\n"]
        if self.firmware != "bios":
            code, empty = next((x for x in (OVMF_SECURE if self.firmware == "secure" else OVMF) if all(map(os.path.exists, x))), (None, None))
            if not code:
                raise Stuck("no OVMF firmware on this computer")
            if not os.path.exists(self.vars):        # a computer that never started this server before
                shutil.copy(empty, self.vars)
                os.chmod(self.vars, 0o600)
            if self.firmware == "secure":
                c += ["-global", "driver=cfi.pflash01,property=secure,value=on"]
            c += ["-drive", f"if=pflash,format=raw,unit=0,readonly=on,file={code}", "-drive", f"if=pflash,format=raw,unit=1,file={self.vars}"]
        first = 1
        if self.stick:                               # the person chose the stick in the boot menu of the computer
            c += ["-drive", f"if=none,id=stick,format=raw,readonly=on,file={self.stick}",
                  "-device", "usb-storage,bus=usb.0,drive=stick,removable=on,serial=STICK0001,bootindex=1"]
            first = 2
        if any(d["bus"] == "sata" for d in self.disks):
            c += ["-device", "ich9-ahci,id=ahci"]
        sata = 0
        for i, d in enumerate(self.disks):
            c += ["-drive", f"if=none,id=d{i},format=raw,cache=unsafe,discard=unmap,detect-zeroes=unmap,file={d['file']}"]
            bus, tail = d["bus"], f"drive=d{i},serial={d['serial']},bootindex={first + i}"
            if bus == "sata":
                c += ["-device", f"ide-hd,bus=ahci.{sata},model={d.get('model', 'BCC Test SSD')},rotation_rate=1,{tail}"]
                sata += 1
            elif bus == "nvme":
                c += ["-device", f"nvme,{tail}"]
            elif bus == "usb":
                c += ["-device", f"usb-storage,bus=usb.0,{tail}"]
            else:
                c += ["-device", f"virtio-blk-pci,{tail}"]
        if self.tap:
            c += ["-netdev", f"tap,id=n0,ifname={self.tap},script=no,downscript=no"]
        else:
            c += ["-netdev", "user,id=n0"]
        c += ["-device", f"{self.nic},netdev=n0,mac={self.mac}" + ("" if self.nic.startswith("usb") else ",romfile=")]
        return c + self.extra

    def start(self) -> None:
        for end in (".qmp", ".port"):
            if os.path.exists(self.sock + end):
                os.unlink(self.sock + end)
        with open(os.path.join(self.folder, f"{self.name}-qemu.log"), "ab") as log:
            self.proc = subprocess.Popen(self.command(), stdin=subprocess.DEVNULL, stdout=log, stderr=log)
        self._qmp = self._connect(".qmp")
        self._reader = self._qmp.makefile("r")
        self._reader.readline()                      # greeting
        self.qmp("qmp_capabilities")
        self._port = self._connect(".port")
        threading.Thread(target=self._listen, args=(self._port,), daemon=True).start()

    def _connect(self, end: str) -> socket.socket:
        for _ in range(100):
            if self.proc.poll() is not None:
                raise Stuck(f"{self.name}: qemu stopped at once, see the log")
            s = socket.socket(socket.AF_UNIX)
            try:
                s.connect(self.sock + end)
                return s
            except OSError:
                s.close()
                time.sleep(0.1)
        raise Stuck(f"{self.name}: no connection to qemu")

    def qmp(self, what: str, **args) -> dict:
        self._qmp.sendall((json.dumps({"execute": what, "arguments": args}) + "\n").encode())
        while line := self._reader.readline():
            r = json.loads(line)
            if "return" in r:
                return r["return"]
            if "error" in r:
                raise Stuck(f"{what}: {r['error'].get('desc')}")
        raise Stuck(f"{self.name}: qemu is gone")

    def pull_plug(self) -> None:
        """Power off without asking the system, like a power cut."""
        if self.proc and self.proc.poll() is None:
            self.proc.kill()
            self.proc.wait(30)

    def off(self, wait: float = 120) -> None:
        """The usual way: shut down from inside."""
        self.run("systemd-run --on-active=1 systemctl poweroff", check=False)
        try:
            self.proc.wait(wait)
        except subprocess.TimeoutExpired:
            self.shot("hangs-while-switching-off")
            self.pull_plug()
            raise Stuck(f"{self.name} does not switch off") from None

    def key(self, *names: str) -> None:
        self.qmp("send-key", keys=[{"type": "qcode", "data": n} for n in names])

    # ------------------------------------------------------------ screen
    def shot(self, title: str) -> str:
        self._shots += 1
        path = os.path.join(self.pictures, f"{self.name}-{self._shots:02d}-{title}.png")
        self.qmp("screendump", filename=path, format="png")
        return path

    def qr(self, seconds: float = 60) -> str:
        """The text of the QR code on the screen, read like a phone would: from a picture."""
        end = time.time() + seconds
        while time.time() < end:
            path = os.path.join(self.pictures, f".{self.name}-qr.png")
            self.qmp("screendump", filename=path, format="png")
            r = subprocess.run(["zbarimg", "-q", "--raw", path], capture_output=True, text=True)
            os.unlink(path)
            if r.stdout.strip():
                return r.stdout.strip().splitlines()[0]
            time.sleep(1)
        self.shot("no-qr-code")
        raise Stuck(f"{self.name}: no QR code on the screen")

    # ------------------------------------------------------------ commands inside
    def _listen(self, port: socket.socket) -> None:
        try:
            for raw in port.makefile("rb"):
                line = raw.decode("utf-8", "replace").strip("\0\r\n ")
                with self._news:
                    if line.endswith("READY"):
                        self.ready += 1
                    elif m := re.fullmatch(r"(\d+) (\d+) ([A-Za-z0-9+/=]*)", line):
                        self._answers[m[1]] = (int(m[2]), base64.b64decode(m[3]).decode("utf-8", "replace").rstrip("\n"))
                    self._news.notify_all()
        except OSError:
            pass

    def wait_ready(self, before: int = 0, seconds: float = 180) -> float:
        """Until the system inside answers (again). before = self.ready at the time of the restart. -> seconds it took"""
        begin = time.time()
        with self._news:
            while self.ready <= before:
                if self.proc.poll() is not None:
                    raise Stuck(f"{self.name}: switched off")
                if time.time() - begin > seconds:
                    break
                self._news.wait(1)
            else:
                return time.time() - begin
        self.shot("does-not-start")
        raise Stuck(f"{self.name}: no answer after {seconds:.0f} seconds")

    def run(self, command: str, seconds: float = 120, check: bool = True) -> str:
        """Runs a bash script as root, -> its output. check: anything but exit code 0 is an error."""
        code, out = self.ask(command, seconds)
        if check and code:
            raise Stuck(f"{self.name}: exit code {code} from: {command[:300]}\n{out[-3000:]}")
        return out

    def ask(self, command: str, seconds: float = 120, picture: bool = True) -> tuple[int, str]:
        with self._news:
            self._id += 1
            me = str(self._id)
        self._port.sendall(f"{me} {base64.b64encode(command.encode()).decode()}\n".encode())
        end = time.time() + seconds
        with self._news:
            while me not in self._answers:
                if self.proc.poll() is not None:
                    raise Stuck(f"{self.name}: switched off during: {command[:200]}")
                if time.time() > end:
                    break
                self._news.wait(1)
            else:
                return self._answers.pop(me)
        if picture:
            self.shot("no-answer")
        raise Stuck(f"{self.name}: no answer within {seconds:.0f} s: {command[:300]}")

    def put(self, path: str, data: bytes, mode: str = "644") -> None:
        text = base64.b64encode(data).decode()
        self.run(f"base64 -d > '{path}' <<'E'\n{text}\nE\nchmod {mode} '{path}'")

    def restart(self, seconds: float = 180) -> float:
        """Restart from inside; -> seconds until the new system answers."""
        before = self.ready
        self.run("systemd-run --on-active=1 systemctl reboot")
        return self.wait_ready(before, seconds)
