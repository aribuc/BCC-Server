# Restoring from the backup

The easy way: start the new computer with the installation stick, choose “Aus Backup wiederherstellen” (restore from a backup), enter the backup key.
Behind it is `deploy/setup/restore.py`. The wizard calls it through `restore.sh`, the key always comes on standard input.

| Call | Answer |
|---|---|
| `find` | JSON list of the backups on this computer: `id`, disk, `last` (latest backup), `nas` (old data disk, if it is still there) |
| `check --source ID` | JSON: `ok`, otherwise `error`; also `versions` with `name`, `time`, `size` and `needed` (the minimum size of the new disk) |
| `run --source ID --version NAME\|latest --nas new\|keep` | Lines `PROGRESS <percent> <text>`, `INFO <note>`, `ERROR <reason>` |

**What comes back:** accounts and PINs, files and photos (still encrypted), the family folder, calendars, the password manager, the smart home, the passwords
of the network drive, keys and certificates, the settings from the administration. That is why the apps trust the new server right away.

**What is new:** Debian itself, the address in the home network (the router assigns it), the key of the new data disk. Night mode stays off until somebody
has checked on the new computer that it wakes up.

**What keeps it safe:** The backup disk is only read. Everything is first collected next to its place and only moved there at the end. If the power goes out,
the same call carries on. A server that is already in use is never overwritten. If a file in the backup is damaged, the rest comes back anyway,
and at the end it says what is missing.
