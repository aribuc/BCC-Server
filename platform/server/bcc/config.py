"""Paths and settings. Every path can be overridden by an environment variable (used by tests)."""
import os


def _p(name: str, default: str) -> str:
    return os.environ.get(name, default)


DB_PATH = _p("BCC_DB", "/var/lib/bcc/bcc.db")
NAS_USERS = _p("BCC_NAS_USERS", "/srv/nas/users")
NAS_FAMILY = _p("BCC_NAS_FAMILY", "/srv/nas/familie")
STORE = _p("BCC_STORE", "/srv/nas/store")         # end-to-end encrypted blocks (only readable on the devices)
DEPLOY_DIR = _p("BCC_DEPLOY_DIR", "/var/lib/bcc-deploy")   # releases from the chats (bcc-dev)
RELEASE = _p("BCC_RELEASE", "/opt/bcc/src/deploy/release")  # time and commit of the version that runs here
HA_KEY = _p("BCC_HA_KEY", "/etc/bcc/ha-key")             # Home Assistant -> /api/ha/check
VPN_KEY = _p("BCC_VPN_KEY", "/etc/bcc/vpn-key")         # encrypts waiting VPN profiles in bcc.db
ALERTS_KEY = _p("BCC_ALERTS_KEY", "/etc/bcc/alerts-key")   # bcc-notify -> /api/alerts/publish
# calendar reminders on devices with a closed app (push.py). Tests only: one more address (host:port) and its certificate authority
PUSH_TEST_HOST = _p("BCC_PUSH_TEST_HOST", "")
PUSH_TEST_CA = _p("BCC_PUSH_TEST_CA", "")
ROOT_CA = _p("BCC_ROOT_CA", "/srv/stacks/caddy/site/bcc-root-ca.crt")   # root certificate of this server, as every device gets it
HEALTH_STATE = _p("BCC_HEALTH_STATE", "/var/lib/bcc/health.state")
BACKUP_STATE = _p("BCC_BACKUP_STATE", "/var/lib/bcc/backup.json")
# The NAS lives on an external USB SSD. If it is not mounted, nothing may be written to /srv/nas
# (it would silently land on the internal SSD). Empty = no check (tests).
NAS_MOUNT = _p("BCC_NAS_MOUNT", "/srv/nas")
PRIV = _p("BCC_PRIV", "/usr/local/sbin/bcc-priv")
USE_SUDO = _p("BCC_USE_SUDO", "1") == "1"

# sessions
ADMIN_IDLE = 15 * 60          # admin: logged out after 15 min without activity
ADMIN_MAX = 8 * 3600          # ... and after 8 h at the latest
NAS_IDLE = 30 * 24 * 3600     # NAS: stays logged in for 30 days (sliding)

# login throttling (per client IP, only affects the login endpoint)
LOGIN_MAX_FAILS = 10
LOGIN_WINDOW = 10 * 60
LOGIN_LOCK = 15 * 60

TRASH_DAYS = 30
FAMILY_QUOTA = None   # family folder (incl. family devices): None = an equal share like every person (user wish 2026-12-12)
MIN_PIN = 4
MIN_ADMIN_PW = 8
SRP_MIN_ITER = 100000        # PBKDF2 rounds a client must use for its SRP verifier (tests lower it)
RESERVED_NAMES = {"root", "nas", "admin", "fbadmin", "bccsysusr", "users", "familie", "trash"}
