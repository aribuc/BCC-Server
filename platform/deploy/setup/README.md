# Setup wizard

`deploy/stick` makes a USB stick that starts a new server; `deploy/setup.sh` starts the same wizard on a Debian 13 somebody installed himself.
The person answers a few questions on the phone (QR code on the server's screen), everything else happens here.

| File | Job |
|---|---|
| `wizard.py`, `web.py`, `channel.py` | web server on port 8099; everything is sealed with the code from the QR code |
| `engine.py` | questions → plan → steps; keeps `/var/lib/bcc-setup/state.json`, goes on after a power cut |
| `machine.py` | the real computer (`tests/pretend.py` is the pretend one) |
| `plan.py`, `disks.py` | what may happen to which disk |
| `steps/*.sh` | one script per step, may be run again at any time. Settings come as `SETUP_*`, secrets on stdin; answers `PROGRESS`, `WAIT` (for the network, goes on by itself), `INFO`, `ERROR`, the rest goes to `/var/log/bcc-setup.log` |
| `restore.py` | brings a server back from its backup (`docs/restore.md`) |
| `screen.py`, `web/` | the screen at the server and the page on the phone |

The last step removes the wizard, its state, its firewall rule and its services (`steps/clean-up.sh`).

## Trying it

- `python3 -m pytest deploy/setup/tests` – rules for disks and plan, the sealed channel.
- `../bcc-wlan` – the list of Wi-Fi networks. `screen.py` opens it when there is no cable. Tests: `tests/test_wlan.py`, with a made-up radio: run `wifi` in `stick/tests/runs.py`.
- `node deploy/setup/tests/paths.mjs` – every way through the pages with a pretend computer (`--pictures <folder>` for pictures).
- `deploy/stick/tests/runs.py` – complete installations in virtual machines, started by `.github/workflows/server-stick.yml`.
