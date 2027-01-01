"""Several disks that hold the files together: what is offered, and what is refused."""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import disks as dk  # noqa: E402
import plan as pl  # noqa: E402


def d(name, gb, kind="hdd", what="empty", raid=None, role=None):
    return {"id": dk.BYID + "ata-" + name, "dev": name, "model": name, "serial": name, "size": gb * dk.GB, "size_text": f"{gb} GB", "kind": kind, "kind_text": "SSD", "role": role, "why": role,
            "starts": True, "raid": raid, "content": {"what": what, "text": what, "keep": what == "bcc-data", "locked": what == "bcc-data"}}


def names(p):
    return p and [(p[k] or "").removeprefix(dk.BYID + "ata-") for k in ("system", "data")] + [[x.removeprefix(dk.BYID + "ata-") for x in p["raid"]], (p["backup"] or "").removeprefix(dk.BYID + "ata-")]


def test_what_is_offered():
    ssd, a, b, c = d("ssd", 250, "ssd"), d("a", 4000), d("b", 4000), d("c", 3990)
    assert names(dk.raid([ssd, a, b])) == ["ssd", "a", ["b"], ""]
    assert names(dk.raid([ssd, a, b, c])) == ["ssd", "a", ["b", "c"], ""]
    assert names(dk.raid([ssd, a, b, d("big", 8000)])) == ["ssd", "a", ["b"], "big"]                     # what is left is for the backup
    assert names(dk.raid([d("x", 1000, "ssd"), d("y", 1000)])) == ["x", "system", ["y"], ""]
    assert names(dk.raid([a, b], fixed_system=True)) == ["", "a", ["b"], ""]
    for none in ([ssd], [ssd, a], [ssd, a, d("half", 2000)], [ssd, a, d("cable", 4000, "usb")], [ssd, a, d("old", 4000, what="bcc-data")], [ssd, a, d("backup", 4000, what="bcc-backup")]):
        assert dk.raid(none) is None


def review(disks, mode="stick", **plan):
    p = pl.clean({"name": "anna", **{k: dk.BYID + "ata-" + v if isinstance(v, str) and k in ("system", "data", "backup") and v != "system" else v for k, v in plan.items()},
                  "raid": [dk.BYID + "ata-" + x for x in plan.get("raid", [])]})
    return pl.review(p, disks, mode, system_ready=mode != "stick")


def test_what_is_refused():
    disks = [d("ssd", 250, "ssd"), d("a", 4000), d("b", 4000), d("small", 2000)]
    fine = review(disks, system="ssd", data="a", raid=["b"])
    assert not fine["errors"] and [e["role"] for e in fine["erase"]] == ["system", "data", "raid"] and "not a backup" in fine["hints"][0]
    for bad in ({"raid": ["small"]}, {"raid": ["gone"]}, {"raid": ["b"], "backup": "b"}, {"raid": ["a"]}, {"raid": ["ssd"]}):
        assert review(disks, **{"system": "ssd", "data": "a", **bad})["errors"], bad
    assert review(disks, mode="own", data="system", raid=["b"])["errors"]


def test_old_files_on_several_disks():
    group = {"id": "1", "level": "raid5", "disks": 3}
    disks = [d("ssd", 250, "ssd"), *(d(x, 4000, what="bcc-data", raid=group) for x in "abc")]
    kept = dk.suggest(disks)
    assert kept["keep"] and kept["backup"] is None and kept["system"].endswith("ssd")                     # the other members are not taken for a backup
    assert not review(disks, system="ssd", data="a", keep=True)["errors"]
    assert not review(disks[:3], system="ssd", data="a", keep=True)["errors"]                            # one may be missing
    assert "Too many" in " ".join(review(disks[:2], system="ssd", data="a", keep=True)["errors"])
    assert "Too many" in " ".join(review(disks[:3], system="ssd", data="a", keep=True, backup="b")["errors"])


def test_the_step_gets_every_disk():
    disks = [d("ssd", 250, "ssd"), d("a", 4000), d("b", 4000), d("c", 4000)]
    p = pl.clean({"system": disks[0]["id"], "data": disks[1]["id"], "raid": [disks[2]["id"], disks[3]["id"]]})
    e = pl.environment(pl.freeze(p, disks, "stick", 0))
    assert e["SETUP_RAID"] == "2" and e["SETUP_RAID2_DISK"] == disks[3]["id"] and e["SETUP_RAID1_SIZE"] == str(4000 * dk.GB)
