# Example files

| File | Belongs to | What for |
|---|---|---|
| [`features`](features) | `/etc/bcc/features` | Which parts run (network drive, password manager, smart home, night mode, DNS filter). Normally the installer sets this. |
| [`power-schedule.json`](power-schedule.json) | `/etc/bcc/power-schedule.json` | Night mode: when the server sleeps and wakes up. `days` = nights, 0 = Monday … 6 = Sunday. Normally set in the administration › “Strom” (power). |

There are **no examples** for the key files in `/etc/bcc/`
(`*-key`, `*.token`, `nas.key`, `borg-passphrase` …). The installer creates them
new and random on every server. They must never end up in the repository.
