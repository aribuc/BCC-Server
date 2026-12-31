"""Fair storage split of the NAS disk.

The family folder (it also holds the family devices like the family laptop) gets an equal share like a person
(config.FAMILY_QUOTA can cap it; None = no cap). The rest of the disk is
divided equally among the person accounts and changes automatically when a person is added or deleted.

A person's part counts: own folder (without "Familie") and own phone backups. The trash is not
counted (it empties itself after 30 days; deleted family files would otherwise burden the deleter).
Uploads/moves over the limit are refused. Writes through the network drive (Samba, family
folder only) can't be stopped here – they are shown and reported instead.
"""
import os
import shutil

from fastapi import HTTPException

from . import config, db, system

FAMILY = "Familie"
TTL = 60          # seconds a measured folder size is reused


def disk_total() -> int:
    """Size of the NAS disk. Since the E2E changeover the plaintext tree (NAS_USERS) is gone: measure the store."""
    for path in (config.STORE, config.NAS_MOUNT, config.NAS_USERS):
        if os.path.isdir(path):
            return shutil.disk_usage(path).total
    raise FileNotFoundError(config.STORE)


def persons() -> list[str]:
    return [r[0] for r in db.conn().execute(
        "SELECT name FROM users WHERE role = 'user' AND kind = 'person' ORDER BY name")]


def parts() -> int:
    """Number of equal parts: every person + the family folder."""
    return len(persons()) + 1


def family_share() -> int:
    equal = disk_total() // parts()
    return equal if config.FAMILY_QUOTA is None else min(config.FAMILY_QUOTA, equal)


def share() -> int:
    """Part of one person."""
    return (disk_total() - family_share()) // max(1, len(persons()))


def _size(path: str, skip_family: bool = False) -> int:
    total = 0
    for root, dirs, files in os.walk(path):
        if skip_family and root == path and FAMILY in dirs:
            dirs.remove(FAMILY)
        for f in files:
            try:
                total += os.lstat(os.path.join(root, f)).st_size
            except OSError:
                pass
    return total


def _backups_dir(user: str) -> str:
    return os.path.join(os.path.dirname(config.NAS_USERS), "backups", user)


def _store(space: str) -> int:
    """Bytes in the end-to-end encrypted store (exact, no cache: cheap database sum)."""
    from .routes_store import store_bytes   # noqa: PLC0415 - avoid an import cycle
    return store_bytes(space)


def user_used(user: str) -> int:
    def measure() -> int:
        return (_size(os.path.join(config.NAS_USERS, user), skip_family=True) + _size(_backups_dir(user))
                + _size(os.path.join(os.path.dirname(config.NAS_USERS), "galerie", user)))
    return system.cached(f"quota:{user}", TTL, measure) + _store(f"own:{user}") + _store(f"locked:{user}")


def family_used() -> int:
    return system.cached("quota:family", TTL, lambda: _size(config.NAS_FAMILY)) + _store("family")


def forget(user: str | None = None) -> None:
    """Measure again next time (after uploads, deletes, moves)."""
    for k in ([f"quota:{user}", f"size:{user}"] if user else []) + ["quota:family"]:
        system._cache.pop(k, None)


def is_family(rel: str) -> bool:
    return (rel or "").replace("\\", "/").strip("/").split("/")[0] == FAMILY


def summary(user: str) -> dict:
    return {"quota": share(), "used": user_used(user), "family_quota": family_share(), "family_used": family_used(), "parts": parts()}


def check(user: str, rel: str, incoming: int) -> None:
    """Refuse when `incoming` more bytes into folder `rel` would go over the part."""
    if incoming <= 0:
        return
    if is_family(rel):
        if family_used() + incoming > family_share():
            raise HTTPException(507, "Der Familienordner ist voll (sein Anteil am NAS ist aufgebraucht). "
                                     "Bitte dort erst Dateien löschen.")
    elif user_used(user) + incoming > share():
        raise HTTPException(507, "Dein Speicherplatz ist voll. Bitte erst Dateien löschen.")


def overview() -> dict:
    """For the Verwaltung: every part with its use."""
    s = share()
    rows = [{"name": p, "used": user_used(p), "quota": s} for p in persons()]
    rows.append({"name": FAMILY, "used": family_used(), "quota": family_share()})
    return {"disk_total": disk_total(), "share": s, "parts": parts(), "rows": rows,
            "over": [r["name"] for r in rows if r["used"] > r["quota"]]}
