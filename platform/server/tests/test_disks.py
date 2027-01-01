"""The storage bars: one entry per real disk, however many there are (made-up /sys and fstab)."""
import os
from types import SimpleNamespace

import pytest

from bcc import system

GB = 1000 ** 3


@pytest.fixture()
def box(tmp_path, monkeypatch):
    """Builds a computer out of block devices and says what is mounted where."""
    sysfs, fstab, features = tmp_path / "sys", tmp_path / "fstab", tmp_path / "features"
    (sysfs / "block").mkdir(parents=True)
    (sysfs / "class/block").mkdir(parents=True)
    fstab.write_text("")
    mounts: dict[str, tuple[str, int, int]] = {}
    monkeypatch.setattr(system, "SYS", str(sysfs))
    monkeypatch.setattr(system, "FSTAB", str(fstab))
    monkeypatch.setattr(system, "FEATURES_FILE", str(features))
    monkeypatch.setattr(system, "_block", lambda path: mounts.get(path, ("",))[0])
    monkeypatch.setattr(os.path, "ismount", lambda path: path in mounts)
    monkeypatch.setattr(system.psutil, "disk_usage", lambda path: SimpleNamespace(
        total=mounts[path][1], used=mounts[path][2], free=mounts[path][1] - mounts[path][2], percent=round(100 * mounts[path][2] / mounts[path][1], 1)))

    def dev(name, on=(), disk="", model="", md=None):
        d = sysfs / "block" / (f"{disk}/{name}" if disk else name)
        d.mkdir(parents=True)
        if disk:
            (d / "partition").write_text("1")
        if model:
            (d / "device").mkdir()
            (d / "device/model").write_text(model + "  \n")
        for x in on:
            (d / "slaves" / x).mkdir(parents=True)
        for k, v in (md or {}).items():
            (d / "md").mkdir(exist_ok=True)
            (d / "md" / k).write_text(str(v) + "\n")
        (sysfs / "class/block" / name).symlink_to(d)

    return SimpleNamespace(dev=dev, mounts=mounts, fstab=fstab, features=features)


def test_one_disk_is_one_bar(box):
    box.dev("sda", model="Old Laptop SSD")
    box.dev("sda2", disk="sda")
    box.dev("sda3", disk="sda")
    box.dev("dm-0", on=["sda3"])
    box.mounts.update({"/": ("sda2", 100 * GB, 10 * GB), "/srv/nas": ("dm-0", 400 * GB, 40 * GB)})
    (disk,) = system.disks_usage()
    assert (disk["name"], disk["raid"], disk["mounted"]) == ("Old Laptop SSD", None, True)
    assert [(p["path"], p["used"]) for p in disk["parts"]] == [("/", 10 * GB), ("/srv/nas", 40 * GB)]


def test_every_disk_has_its_own_bar_and_a_missing_one_is_shown(box):
    for x in "ab":
        box.dev(f"sd{x}", model=f"Disk {x}")
    box.dev("dm-0", on=["sdb"])
    box.mounts.update({"/": ("sda", 100 * GB, 10 * GB), "/srv/nas": ("dm-0", 400 * GB, 40 * GB)})
    assert [d["name"] for d in system.disks_usage()] == ["Disk a", "Disk b"]
    box.fstab.write_text("# /dev/x /srv/backup ext4\nUUID=1 /srv/backup ext4 nofail 0 2\n")
    last = system.disks_usage()[-1]
    assert (last["id"], last["mounted"], last["parts"]) == ("/srv/backup", False, [])


def test_raid(box):
    for x in "abc":
        box.dev(f"sd{x}", model=f"Disk {x}")
    box.dev("md127", on=["sdb", "sdc"], md={"level": "raid1", "raid_disks": 2, "degraded": 0, "sync_action": "resync", "sync_completed": "250 / 1000"})
    box.dev("dm-0", on=["md127"])
    for x in "de":
        box.dev(f"sd{x}", model="Same disk")
    box.dev("md126", on=["sdd", "sde"], md={"level": "raid1", "raid_disks": 2, "degraded": 1})
    box.mounts.update({"/": ("sda", 100 * GB, 10 * GB), "/srv/nas": ("dm-0", 400 * GB, 40 * GB), "/srv/backup": ("md126", 400 * GB, 40 * GB)})
    one, two, three = system.disks_usage()
    assert one["raid"] is None
    assert two["name"] == "Disk b + Disk c" and two["raid"] == {"level": "1", "disks": 2, "missing": 0, "syncing": 25}
    assert three["name"] == "2 × Same disk" and three["raid"] == {"level": "1", "disks": 2, "missing": 1, "syncing": None}


def test_a_part_that_is_off(box):
    assert system.feature("samba")              # no file: everything is on
    box.features.write_text("# parts\nsamba=off\nnightmode=on\n")
    assert not system.feature("samba") and system.feature("nightmode") and system.feature("vaultwarden")
